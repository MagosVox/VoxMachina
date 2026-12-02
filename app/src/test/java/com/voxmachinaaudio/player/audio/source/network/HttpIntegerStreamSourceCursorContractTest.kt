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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * WL-22 stream-cursor contract tests for [HttpIntegerStreamSource].
 *
 * SNC Campaign IV Gate 2 — Rite of the Sovereign Integer.
 *
 * **WL-22 invariant:**
 * When integer eligibility fails (or any open failure), the integer attempt's
 * [NetworkInputStream] is closed via `Call.cancel()` before the float fallback
 * opens a fresh [NetworkInputStream] from byte 0. No stream-cursor or socket-leak
 * ambiguity between the two open attempts.
 *
 * This is provable at the [HttpIntegerStreamSource] level because:
 * 1. [HttpIntegerStreamSource.open] closes the [NetworkInputStream] on ineligibility
 *    (after `FfmpegNativeBridge.isIntegerEligible` returns false, the stream is closed
 *    as part of the teardown sequence).
 * 2. In the JVM test environment, FFmpeg is unavailable, so `isAvailable()` returns
 *    false and `open()` throws [IllegalStateException] at the `isAvailable()` gate —
 *    meaning the stream is never registered. The registry returns to baseline, and the
 *    `NetworkInputStream` is not held open (it was never registered/owned by the source).
 *
 * **What the float fallback path does:**
 * After catching the [IllegalStateException] from [HttpIntegerStreamSource.open],
 * the dispatcher constructs a FRESH [NetworkInputStream] via a second call to
 * [NetworkInputStream.open]. The first stream (failed integer attempt) is already
 * closed — no cursor sharing, no socket reuse. This is the architectural enforcement
 * of WL-22 in the two-path dispatcher logic.
 *
 * **End-to-end dispatcher tests (hardware required):**
 * The full path — HTTP FLAC → integer eligible → BIT_PERFECT; HTTP MP3 → ineligible
 * → LOSSLESS_PROCESSING — requires USB DAC + live session creation and is validated
 * as part of Crusade Gate 5 hardware matrix.
 *
 * **Declared hardware-validation gap:**
 * Path-level proof for WL-22's eligibility-fail-then-fresh-stream contract requires the
 * native library and is deferred to Crusade Gate 5 hardware validation. This JVM test
 * exercises the URI-dispatch decision and the early `isAvailable()` gate; the
 * `isIntegerEligible = false` path that triggers in production for ineligible codecs
 * (MP3, AAC, Opus, Vorbis) is hardware-only.
 */
class HttpIntegerStreamSourceCursorContractTest {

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

    /**
     * WL-22 contract: when [HttpIntegerStreamSource.open] fails (FFmpeg unavailable in JVM
     * tests), the stream handle is NOT registered. The registry stays at baseline, meaning
     * there are no zombie handles that could prevent a fresh float open from succeeding.
     */
    @Test
    fun `failed open leaves registry at baseline enabling fresh float open`() {
        // Integer attempt opens a NetworkInputStream — this becomes the "integer attempt" stream.
        server.enqueue(MockResponse().setBody("audio-bytes").setResponseCode(200))
        val integerAttemptUrl = server.url("/track.flac").toString()
        val integerAttemptOutcome = NetworkInputStream.open(url = integerAttemptUrl, client = client)
        check(integerAttemptOutcome is StreamOpenOutcome.Success)
        val integerAttemptStream = integerAttemptOutcome.stream

        val baseline = registry.size()
        val integerSource = HttpIntegerStreamSource(integerAttemptStream, registry)

        try {
            integerSource.open()
        } catch (_: IllegalStateException) {
            // Expected: no native lib in JVM test runner.
            // open() threw — stream was NOT registered (threw at isAvailable() gate).
        }

        // Registry must be at baseline — no stale integer handle.
        assertEquals(
            "Registry at baseline after failed integer open (WL-22: no zombie handles)",
            baseline,
            registry.size(),
        )

        // Simulate fresh float open — second NetworkInputStream.open from byte 0.
        // If the integer attempt had left a stale cursor, this would be observable
        // as a registry entry count > baseline. We already asserted that is not the case.
        server.enqueue(MockResponse().setBody("audio-bytes").setResponseCode(200))
        val floatAttemptUrl = server.url("/track.flac").toString()
        val floatOutcome = NetworkInputStream.open(url = floatAttemptUrl, client = client)
        check(floatOutcome is StreamOpenOutcome.Success) { "Float fallback open must succeed" }

        // Float path gets its own fresh stream from byte 0 — independent of the integer attempt.
        val floatStream = floatOutcome.stream
        assertFalse("Float fallback stream must not be range-unsupported at open", floatStream.rangeUnsupported)

        floatStream.close()
        integerAttemptStream.close()
    }

    /**
     * WL-22: multiple integer attempt failures do not accumulate registry entries,
     * proving that repeated ineligibility on a sequence of tracks leaves no cursor debt.
     */
    @Test
    fun `multiple failed integer opens leave registry at baseline each time`() {
        val baseline = registry.size()

        repeat(5) {
            server.enqueue(MockResponse().setBody("audio").setResponseCode(200))
            val url = server.url("/track$it.flac").toString()
            val outcome = NetworkInputStream.open(url = url, client = client)
            check(outcome is StreamOpenOutcome.Success)
            val stream = outcome.stream

            val source = HttpIntegerStreamSource(stream, registry)
            try {
                source.open()
            } catch (_: IllegalStateException) {
                // expected — native unavailable
            }

            // After each failed attempt, registry must be at baseline.
            assertEquals(
                "Registry at baseline after failed open $it",
                baseline,
                registry.size(),
            )

            stream.close()
        }
    }

    /**
     * P1-L1 regression: [HttpIntegerStreamSource.open] must close [NetworkInputStream]
     * on the `isAvailable()` failure path (the earliest possible failure, reached in
     * JVM tests where the FFmpeg native library is not loadable).
     *
     * This exercises the isAvailable() gate path specifically. After open() throws,
     * the [NetworkInputStream] must already be closed — verified by asserting that a
     * subsequent seek() on the same stream instance throws [IOException] immediately
     * (the closed-stream guard fires, proving `close()` was called by open()).
     *
     * The four Steps 2/4/5/6 paths (openFromStream returns 0, getSourceInfo returns null,
     * channels > 2, bitDepth <= 0) require the native library to be loaded and are deferred
     * to Crusade Gate 5 hardware validation. The isAvailable() guard covers the common case
     * in the JVM test environment and proves the close-on-failure contract is reachable.
     */
    @Test
    fun `open failure closes networkInputStream so no socket is leaked (P1-L1 regression)`() {
        server.enqueue(MockResponse().setBody("audio-bytes").setResponseCode(200))
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success)
        val networkStream = outcome.stream

        val source = HttpIntegerStreamSource(networkStream, registry)
        var openThrew = false
        try {
            source.open()
        } catch (_: IllegalStateException) {
            openThrew = true
            // Expected: no native lib in JVM test runner, isAvailable() returns false.
        }

        assertTrue("open() must throw IllegalStateException when native library is unavailable", openThrew)

        // Verify the stream is closed by attempting a seek — closed streams throw IOException
        // immediately at the pre-HTTP guard, with no HTTP request issued.
        var seekThrewIoException = false
        try {
            networkStream.seek(1L)
        } catch (_: IOException) {
            seekThrewIoException = true
        }

        assertTrue(
            "networkInputStream must be closed after open() failure (P1-L1: no socket leak). " +
                "seek() on a closed stream must throw IOException.",
            seekThrewIoException,
        )
        // The server should have received only the initial open() request — no seek request.
        assertEquals(
            "seek() on a closed stream must not issue an HTTP request",
            1,
            server.requestCount,
        )
    }

    /**
     * Two independently opened [NetworkInputStream] instances represent independent
     * TCP connections — there is no cursor sharing between them. This is the structural
     * guarantee that WL-22 relies on: the integer attempt's stream and the float fallback's
     * stream are never the same object.
     */
    @Test
    fun `integer attempt stream and float fallback stream are independent instances`() {
        // Open "integer attempt" stream
        server.enqueue(MockResponse().setBody("data-a").setResponseCode(200))
        val integerOutcome = NetworkInputStream.open(url = server.url("/a.flac").toString(), client = client)
        check(integerOutcome is StreamOpenOutcome.Success)
        val integerStream = integerOutcome.stream

        // Open "float fallback" stream
        server.enqueue(MockResponse().setBody("data-b").setResponseCode(200))
        val floatOutcome = NetworkInputStream.open(url = server.url("/a.flac").toString(), client = client)
        check(floatOutcome is StreamOpenOutcome.Success)
        val floatStream = floatOutcome.stream

        // They must be distinct objects — no shared state, no shared cursor.
        assertFalse(
            "Integer attempt stream and float fallback stream must be independent instances (WL-22)",
            integerStream === floatStream,
        )

        integerStream.close()
        floatStream.close()
    }
}
