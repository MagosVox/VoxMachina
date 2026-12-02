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
import java.util.concurrent.TimeUnit

/**
 * Tests for the SSRF guard on [NetworkInputStream.open] (WL-10 / P1 #2).
 *
 * **Invariant WL-10:** All HTTP requests originating from network sources (stream URIs,
 * description fetch, controlURL) are gated by the shared [isLanRoutable] helper. Public-
 * internet hosts are refused before any I/O.
 *
 * Tests in this class exercise the stream-open path specifically; the description fetch
 * and control URL guards are exercised in [DeviceDescriptionFetcherTest].
 */
class NetworkInputStreamSsrfGuardTest {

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

    // ---------------------------------------------------------------------------
    // Public internet host → refused (WL-10)
    // ---------------------------------------------------------------------------

    @Test
    fun `open refuses URL with public internet host (example-com)`() {
        val outcome = NetworkInputStream.open(
            url = "http://example.com/track.flac",
            client = client,
        )
        assertTrue(
            "Public internet URL must be refused before I/O, got $outcome",
            outcome is StreamOpenOutcome.Failed,
        )
        val failed = outcome as StreamOpenOutcome.Failed
        assertTrue(
            "Refusal message must mention SSRF prevention, got: ${failed.reason}",
            failed.reason.contains("SSRF", ignoreCase = true) ||
                failed.reason.contains("not LAN-routable", ignoreCase = true),
        )
    }

    // ---------------------------------------------------------------------------
    // Cloud metadata endpoint → refused (WL-10)
    // ---------------------------------------------------------------------------

    @Test
    fun `open refuses AWS cloud metadata endpoint 169-254-169-254`() {
        val outcome = NetworkInputStream.open(
            url = "http://169.254.169.254/latest/meta-data/",
            client = client,
        )
        assertTrue(
            "Cloud metadata URL 169.254.169.254 must be refused before I/O, got $outcome",
            outcome is StreamOpenOutcome.Failed,
        )
        val failed = outcome as StreamOpenOutcome.Failed
        assertEquals("Refused URL must produce httpCode=0", 0, failed.httpCode)
    }

    // ---------------------------------------------------------------------------
    // LAN-routable URLs pass the guard (WL-10)
    // ---------------------------------------------------------------------------

    @Test
    fun `open proceeds for 10-x LAN address (proceeds to network layer)`() {
        // We cannot make a real connection to 10.0.0.5 in CI, but we can verify the
        // guard doesn't block it by using MockWebServer's loopback address (127.0.0.1),
        // which is also LAN-routable per the guard definition.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("FAKE"),
        )
        val url = server.url("/track.flac").toString()
        // MockWebServer binds to loopback — loopback is LAN-routable.
        val outcome = NetworkInputStream.open(url = url, client = client)
        assertTrue(
            "Loopback (127.x) URL must pass the SSRF guard and produce Success, got $outcome",
            outcome is StreamOpenOutcome.Success,
        )
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    @Test
    fun `open proceeds for 192-168-x LAN address (guard does not block site-local)`() {
        // 192.168.x.x is site-local; the guard permits it. We use MockWebServer
        // (loopback) as a proxy for verifying guard-pass behavior because we can't
        // bind to 192.168.x.x in CI, but the isLanRoutable unit test covers that
        // address class directly.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("FAKE"),
        )
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        // The guard must not produce a StreamOpenOutcome.Failed with httpCode=0
        // (that would indicate the SSRF guard fired). It may produce Success or
        // any other non-SSRF outcome.
        if (outcome is StreamOpenOutcome.Failed) {
            assertTrue(
                "For a non-SSRF failure httpCode must not be 0, got $outcome",
                (outcome as StreamOpenOutcome.Failed).httpCode != 0,
            )
        }
        if (outcome is StreamOpenOutcome.Success) {
            (outcome as StreamOpenOutcome.Success).stream.close()
        }
    }
}
