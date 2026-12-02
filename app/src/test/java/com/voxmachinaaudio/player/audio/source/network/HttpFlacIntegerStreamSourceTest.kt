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
 * Unit tests for [HttpFlacIntegerStreamSource].
 *
 * Rite of the Sightless Decoder, Gate 2 §11.1 — integer-lane completion.
 *
 * **Native dependency note (mirrors [HttpIntegerStreamSourceTest]'s own KDoc):**
 * The JVM unit test runner cannot load `libvoxmachina_secundus_transport.so`, so tests
 * requiring [HttpFlacIntegerStreamSource.open] to succeed with actual libFLAC integer
 * decoding are deferred to device bench (campaign doc §11.1 verify-point — the native
 * `readFramesInteger`-over-stream round-trip is OWED, carried alongside Gate 1's own
 * OWED device-proof, per §10/§11).
 *
 * **Pure-JVM tests exercised here (byte-for-byte the same boundary [HttpIntegerStreamSourceTest]
 * exercises for its ffmpeg sibling):**
 * - [close] before [open] — idempotent, no crash.
 * - [close] after failed [open] — registry returns to baseline (no leak).
 * - Multiple failed opens do not accumulate registry entries.
 * - [observedContentType] and [rangeUnsupported] delegated from [NetworkInputStream].
 */
class HttpFlacIntegerStreamSourceTest {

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

    /**
     * TA1 (what tested): [close] called before [open] on a freshly constructed
     *   [HttpFlacIntegerStreamSource] does not throw, and a second [close] call
     *   is likewise silent.
     * TA2 (user-observable): a source that never opened must never crash the
     *   caller's teardown path (e.g. a superseded prewarm build).
     * TA3 (semantics): [close]'s idempotency contract holds even when
     *   [decoderHandle]/`streamHandle` were never set (both stay at their `0L`
     *   default, so every teardown branch's `!= 0L` guard is a no-op).
     */
    @Test
    fun `close before open is idempotent and does not throw`() {
        val stream = openStream()
        val source = HttpFlacIntegerStreamSource(stream, registry)
        source.close()
        source.close()
        stream.close()
    }

    /**
     * TA1 (what tested): [HttpFlacIntegerStreamSource.open] on the JVM test
     *   runner (no native libFLAC library loaded) throws [IllegalStateException]
     *   at the [com.voxmachinaaudio.player.audio.decode.FlacNativeBridge.isAvailable]
     *   gate, BEFORE [registry] registration — the stream is closed on this exact
     *   path (mirrors [HttpIntegerStreamSource]'s identical native-unavailable arm).
     * TA2 (user-observable): a failed prewarm/session build must never leak the
     *   underlying OkHttp `Call`/TCP socket or a stale [StreamHandleRegistry] entry.
     * TA3 (semantics): [StreamHandleRegistry.size] returns to its pre-call baseline —
     *   the registry-first invariant every native-bridge source in this package shares.
     */
    @Test
    fun `failed open due to native unavailable leaves registry at baseline`() {
        val baseline = registry.size()
        val stream = openStream()
        val source = HttpFlacIntegerStreamSource(stream, registry)

        val threw = try {
            source.open()
            false
        } catch (e: IllegalStateException) {
            true
        }

        assert(threw) { "Expected IllegalStateException from open() without native lib" }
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
            val source = HttpFlacIntegerStreamSource(stream, registry)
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

    @Test
    fun `observedContentType is delegated from NetworkInputStream`() {
        val stream = openStream(contentType = "audio/flac")
        val source = HttpFlacIntegerStreamSource(stream, registry)
        assertEquals("audio/flac", source.observedContentType)
        stream.close()
    }

    @Test
    fun `rangeUnsupported is delegated from NetworkInputStream`() {
        val stream = openStream()
        val source = HttpFlacIntegerStreamSource(stream, registry)
        assertEquals(false, source.rangeUnsupported)
        stream.close()
    }

    @Test
    fun `close after failed open does not crash and registry stays at baseline`() {
        val baseline = registry.size()
        val stream = openStream()
        val source = HttpFlacIntegerStreamSource(stream, registry)

        try {
            source.open()
        } catch (_: IllegalStateException) {
            // expected — native unavailable
        }

        source.close()
        source.close()

        assertEquals(
            "Registry must be at baseline after failed open + close",
            baseline,
            registry.size(),
        )
    }
}
