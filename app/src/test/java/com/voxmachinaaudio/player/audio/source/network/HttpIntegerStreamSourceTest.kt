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

package com.voxmachinaaudio.player.audio.source.network

import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [HttpIntegerStreamSource].
 *
 * SNC Campaign IV — Rite of the Sovereign Integer (WL-20 / WL-21).
 *
 * **Native dependency note:**
 * The JVM unit test runner cannot load `libvoxmachina_ffmpeg.so`, so tests that require
 * [HttpIntegerStreamSource.open] to succeed with actual FFmpeg integer decoding are deferred
 * to Gate 4 hardware validation and instrumented test execution on device.
 *
 * **Pure-JVM tests exercised here:**
 * - [close] before [open] — idempotent, no crash.
 * - [close] after failed [open] — registry returns to baseline (no leak).
 * - Multiple failed opens do not accumulate registry entries.
 * - [observedContentType] and [rangeUnsupported] delegated from [NetworkInputStream].
 * - Registry baseline is preserved across multiple open-fail cycles.
 *
 * **Integration tests (Gate 4 / instrumented):**
 * - `open()` with MockWebServer-served FLAC (eligible) → `sourceBitDepth`, `sampleRateHz`,
 *   `channelCount` populated correctly; `RenderFidelity.BIT_PERFECT` asserted.
 * - `open()` with MP3 (ineligible: float-native codec) → [IllegalStateException].
 * - `readBytes` round-trip: byte arrays from [HttpIntegerStreamSource] and
 *   [com.voxmachinaaudio.player.audio.decode.FfmpegIntegerPcmSource] of the same FLAC
 *   match exactly (WL-21 byte-identical proof).
 * - `close()` idempotency.
 * - `seekTo` propagates to native (AVIO seek callback fires).
 * - StreamHandleRegistry leak test — open+close 100 sources → registry unchanged.
 */
class HttpIntegerStreamSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var registry: StreamHandleRegistry
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        registry = StreamHandleRegistry()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun openStream(body: String = "data", contentType: String? = null): NetworkInputStream {
        val response = MockResponse().setBody(body).setResponseCode(200)
        if (contentType != null) response.addHeader("Content-Type", contentType)
        server.enqueue(response)
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    // -----------------------------------------------------------------------
    // Close-before-open (idempotent)
    // -----------------------------------------------------------------------

    @Test
    fun `close before open is idempotent and does not throw`() {
        val stream = openStream()
        val source = HttpIntegerStreamSource(stream, registry)
        // close() without open() must be safe
        source.close()
        source.close()  // double-close also safe
        stream.close()  // stream was never registered; close it manually
    }

    // -----------------------------------------------------------------------
    // Registry leak prevention on failed open
    // -----------------------------------------------------------------------

    @Test
    fun `failed open due to native unavailable leaves registry at baseline`() {
        // FFmpeg native library is unavailable in JVM tests.
        // open() will fail when FfmpegNativeBridge.isAvailable() returns false.
        // The source must unregister the stream handle before throwing.
        val baseline = registry.size()
        val stream = openStream()
        val source = HttpIntegerStreamSource(stream, registry)

        val threw = try {
            source.open()
            false
        } catch (e: IllegalStateException) {
            true
        }

        // open() MUST have thrown in JVM test runner (no native lib)
        assert(threw) { "Expected IllegalStateException from open() without native lib" }

        // Registry must be back at baseline — no stale handle
        assertEquals(
            "Registry must return to baseline after failed open()",
            baseline,
            registry.size(),
        )

        stream.close()
    }

    @Test
    fun `multiple failed opens do not accumulate registry entries`() {
        val baseline = registry.size()

        repeat(10) {
            val stream = openStream()
            val source = HttpIntegerStreamSource(stream, registry)
            try {
                source.open()
            } catch (_: IllegalStateException) {
                // expected in JVM test runner (no native lib)
            }
            stream.close()
        }

        assertEquals(
            "Registry must remain at baseline after 10 failed opens",
            baseline,
            registry.size(),
        )
    }

    // -----------------------------------------------------------------------
    // observedContentType / rangeUnsupported delegation
    // -----------------------------------------------------------------------

    @Test
    fun `observedContentType is delegated from NetworkInputStream`() {
        val stream = openStream(contentType = "audio/flac")
        val source = HttpIntegerStreamSource(stream, registry)
        assertEquals("audio/flac", source.observedContentType)
        stream.close()
    }

    @Test
    fun `rangeUnsupported is delegated from NetworkInputStream`() {
        val stream = openStream()
        val source = HttpIntegerStreamSource(stream, registry)
        assertEquals(false, source.rangeUnsupported)
        stream.close()
    }

    // -----------------------------------------------------------------------
    // close() after failed open — no registry leak even with explicit close call
    // -----------------------------------------------------------------------

    @Test
    fun `close after failed open does not crash and registry stays at baseline`() {
        val baseline = registry.size()
        val stream = openStream()
        val source = HttpIntegerStreamSource(stream, registry)

        try {
            source.open()
        } catch (_: IllegalStateException) {
            // expected — native unavailable
        }

        // Explicit close after failed open must be safe and idempotent
        source.close()
        source.close()

        assertEquals(
            "Registry must be at baseline after failed open + close",
            baseline,
            registry.size(),
        )
    }
}
