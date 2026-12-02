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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Tests for HTTP 416 typed exception handling in [NetworkInputStream.seek] (C3 / WL-6).
 *
 * **Invariant WL-6:** HTTP 416 surfaces as [NetworkInputStream.RangeNotSatisfiableException],
 * distinguishable from generic [IOException]. Supertype is [IOException] so the FFmpeg AVIO
 * bridge's existing IOException → AVERROR(EIO) mapping is unaffected.
 *
 * Covers:
 * 1. 416 response → [NetworkInputStream.RangeNotSatisfiableException] thrown.
 * 2. Exception message contains the offset for diagnostics.
 * 3. [RangeNotSatisfiableException] is-a [IOException] (native bridge contract preserved).
 * 4. Non-416 non-2xx responses still produce plain [IOException].
 */
class NetworkInputStream416Test {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun openStream(): NetworkInputStream {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("ABCDEFGHIJKLMNOPQRSTUVWXYZ"),
        )
        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        return (outcome as StreamOpenOutcome.Success).stream
    }

    @Test
    fun `seek with 416 response throws RangeNotSatisfiableException`() {
        val stream = openStream()
        server.enqueue(MockResponse().setResponseCode(416))

        var thrown: Exception? = null
        try {
            stream.seek(999L)
        } catch (e: Exception) {
            thrown = e
        } finally {
            stream.close()
        }

        assertNotNull("seek with 416 must throw", thrown)
        assertTrue(
            "Exception must be RangeNotSatisfiableException but was ${thrown?.javaClass?.simpleName}",
            thrown is NetworkInputStream.RangeNotSatisfiableException,
        )
    }

    @Test
    fun `RangeNotSatisfiableException is-a IOException`() {
        val stream = openStream()
        server.enqueue(MockResponse().setResponseCode(416))

        var thrown: Exception? = null
        try {
            stream.seek(500L)
        } catch (e: Exception) {
            thrown = e
        } finally {
            stream.close()
        }

        assertNotNull(thrown)
        assertTrue(
            "RangeNotSatisfiableException must be a subclass of IOException (native bridge contract)",
            thrown is IOException,
        )
    }

    @Test
    fun `RangeNotSatisfiableException message contains the byte offset`() {
        val stream = openStream()
        server.enqueue(MockResponse().setResponseCode(416))

        var message: String? = null
        try {
            stream.seek(1234L)
        } catch (e: NetworkInputStream.RangeNotSatisfiableException) {
            message = e.message
        } finally {
            stream.close()
        }

        assertNotNull("Exception must have a message", message)
        assertTrue(
            "Exception message must contain offset '1234' for diagnostics, got: '$message'",
            message!!.contains("1234"),
        )
    }

    @Test
    fun `seek with 404 still throws plain IOException not RangeNotSatisfiableException`() {
        val stream = openStream()
        server.enqueue(MockResponse().setResponseCode(404))

        var thrown: Exception? = null
        try {
            stream.seek(100L)
        } catch (e: Exception) {
            thrown = e
        } finally {
            stream.close()
        }

        assertNotNull("seek with 404 must throw", thrown)
        assertTrue(
            "404 must throw IOException (not RangeNotSatisfiableException)",
            thrown is IOException,
        )
        assertTrue(
            "404 must NOT throw RangeNotSatisfiableException",
            thrown !is NetworkInputStream.RangeNotSatisfiableException,
        )
    }

    @Test
    fun `seek with 416 does not issue a second request after throwing`() {
        val stream = openStream()
        server.enqueue(MockResponse().setResponseCode(416))

        try {
            stream.seek(50L)
        } catch (_: IOException) {
            // Expected
        } finally {
            stream.close()
        }

        // Initial open (1) + seek request (1) = 2 total requests.
        assertEquals(
            "Exactly 2 HTTP requests expected (open + seek)",
            2,
            server.requestCount,
        )
    }
}
