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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * [NetworkInputStream.open] Content-Length response-integrity coverage —
 * Native Tongues G2 Gate B (`memory/proposed/campaign_rite_of_the_second_tongue.md`
 * §4, R-G2-5).
 *
 * **`Content-Length: 0` typed refusal.** Empirically observed against
 * Jellyfin's `/Audio/{id}/stream?static=true` endpoint (jellyfin#13082) but
 * the cure landed LANE-AGNOSTICALLY inside [NetworkInputStream.open] itself
 * (see that method's own inline KDoc) — this suite proves the cure fires for
 * ANY lane's URL shape (the check has no Jellyfin-specific gate) and, in the
 * companion [NetworkInputStreamTest] cohort, that every EXISTING
 * `open_with_2xx_returns_Success_*` case is untouched (none of them declares
 * `Content-Length: 0` — the NT-I5 drift pin lives there, not duplicated here).
 *
 * **jellyfin#15295-class docket — Content-Length/body-length mismatch.** A
 * response whose declared `Content-Length` EXCEEDS its actual body length
 * must fail typed at read time, never silently truncate or hang. This suite
 * documents that the EXISTING machinery (OkHttp's own fixed-length response
 * body source, which enforces the declared length against what the
 * connection actually delivers) already catches this — no new production
 * code was required for this docket item; see the campaign doc's own R-G2-5
 * text: "if the existing machinery already catches it, the test documents
 * that."
 */
class NetworkInputStreamContentLengthTest {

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

    @Test
    fun `open with 200 and Content-Length 0 returns typed Failed, not Success`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setHeader("Content-Length", "0")
                .setBody(""),
        )

        val outcome = NetworkInputStream.open(server.url("/Audio/t1/stream").toString(), client)

        assertTrue("expected Failed but got $outcome", outcome is StreamOpenOutcome.Failed)
        val failed = outcome as StreamOpenOutcome.Failed
        assertEquals(200, failed.httpCode)
        assertTrue(failed.reason.contains("Content-Length"))
    }

    @Test
    fun `open with a normal non-zero Content-Length still succeeds (NT-I5 drift pin)`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("some-flac-bytes"),
        )

        val outcome = NetworkInputStream.open(server.url("/stream.flac").toString(), client)

        assertTrue("expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    @Test
    fun `open with 200 and an absent Content-Length (chunked) still succeeds`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody("chunked-flac-bytes", 4),
        )

        val outcome = NetworkInputStream.open(server.url("/stream.flac").toString(), client)

        assertTrue("expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    /**
     * jellyfin#15295-class docket: declared `Content-Length` (99999) exceeds
     * the actual body (14 bytes). MockWebServer streams exactly the declared
     * body and then closes the connection — OkHttp's fixed-length source
     * detects the premature close against the promised length and throws
     * [IOException] out of the blocked read, rather than returning a
     * truncated `-1` EOF as if the resource legitimately ended there.
     */
    @Test
    fun `Content-Length exceeding actual body length fails typed at read, not silent truncation`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("short-14bytes-")
                .setHeader("Content-Length", "99999"),
        )

        val outcome = NetworkInputStream.open(server.url("/Audio/t1/stream").toString(), client)
        assertTrue("expected Success (headers alone don't reveal the lie)", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        try {
            var thrown = false
            val buf = ByteArray(64)
            try {
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                }
            } catch (e: IOException) {
                thrown = true
            }
            assertTrue(
                "expected an IOException from OkHttp's fixed-length body source when the " +
                    "connection closes before the declared Content-Length is satisfied",
                thrown,
            )
        } finally {
            stream.close()
        }
    }
}
