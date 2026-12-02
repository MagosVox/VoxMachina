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
 * Unit tests for [HttpFlacStreamSource].
 *
 * Rite of the Sightless Decoder, Gate 2.
 *
 * **Native dependency note (mirrors [HttpPcmStreamSourceTest]):**
 * The JVM unit test runner cannot load `libvoxmachina_secundus_transport.so`, so tests
 * that require [HttpFlacStreamSource.open] to succeed with native libFLAC decoding
 * (streamInfo population, ReplayGain extraction, decode + seek, the tell/length/eof
 * round-trip through the Gate 1 stream bridge) are deferred to hardware validation and
 * instrumented test execution on device — see the campaign doc's owed device-proof
 * (`memory/proposed/campaign_rite_of_the_sightless_decoder.md` §10).
 *
 * **Pure-JVM tests exercised here:**
 * - [close] before [open] — idempotent, no crash.
 * - [close] after failed [open] — registry returns to baseline (no leak).
 * - Registry baseline is preserved across multiple open-fail cycles.
 * - `observedContentType` / `rangeUnsupported` delegation from [NetworkInputStream].
 */
class HttpFlacStreamSourceTest {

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

    private fun openStream(body: String = "data"): NetworkInputStream {
        server.enqueue(MockResponse().setBody(body).setResponseCode(200))
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    // -----------------------------------------------------------------------
    // Close-before-open (idempotent)
    // -----------------------------------------------------------------------

    /**
     * TA1 (what tested): Constructs [HttpFlacStreamSource] over a freshly-opened
     *   [NetworkInputStream] without ever calling [HttpFlacStreamSource.open]; calls
     *   [HttpFlacStreamSource.close] twice.
     *
     * TA2 (user-observable): A playback attempt that is abandoned before the decoder
     *   ever opens (e.g. rapid track-skip during a still-in-flight network probe) never
     *   crashes the app and never leaks a socket the user would notice as a stuck
     *   "loading" spinner or battery drain.
     *
     * TA3 (semantics): Preserves BD-I7 (lifecycle) — [close] is idempotent and safe to
     *   call on a never-opened source, mirroring [HttpPcmStreamSourceTest]'s identical
     *   pin for the ffmpeg sibling.
     */
    @Test
    fun `close before open is idempotent and does not throw`() {
        val stream = openStream()
        val source = HttpFlacStreamSource(stream, registry)
        // close() without open() must be safe
        source.close()
        source.close()  // double-close also safe
        stream.close()  // stream was never registered; close it manually
    }

    // -----------------------------------------------------------------------
    // Registry leak prevention on failed open
    // -----------------------------------------------------------------------

    /**
     * TA1 (what tested): Calls [HttpFlacStreamSource.open] in the JVM test runner (no
     *   native libFLAC library loaded); asserts it throws [IllegalStateException] and
     *   that [StreamHandleRegistry.size] returns to its pre-call baseline.
     *
     * TA2 (user-observable): If the native FLAC decoder is unavailable (corrupted APK,
     *   unsupported ABI), the failed attempt never leaves a phantom entry that would
     *   accumulate across repeated playback attempts and eventually degrade the app
     *   (unbounded native-adjacent bookkeeping growth the user would perceive as memory
     *   pressure or slowdown over a long listening session).
     *
     * TA3 (semantics): Preserves BD-I7 (lifecycle) — no leaked stream handle on an
     *   [HttpFlacStreamSource.open] failure path, mirroring [HttpPcmStreamSourceTest]'s
     *   identical pin.
     */
    @Test
    fun `failed open due to native unavailable leaves registry at baseline`() {
        // Native libFLAC library is unavailable in JVM tests.
        // open() will fail when FlacNativeBridge.isAvailable() returns false.
        val baseline = registry.size()
        val stream = openStream()
        val source = HttpFlacStreamSource(stream, registry)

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

    /**
     * TA1 (what tested): Repeats the failed-open cycle from the prior test 10 times in
     *   a loop (fresh stream + fresh source each iteration); asserts
     *   [StreamHandleRegistry.size] never drifts from baseline.
     *
     * TA2 (user-observable): Repeated failed playback attempts on a device without the
     *   native FLAC library (or during a transient native-load race) never accumulate
     *   leaked bookkeeping — the tenth attempt behaves identically to the first.
     *
     * TA3 (semantics): Preserves BD-I7 (lifecycle) across N cycles, not merely one —
     *   mirroring [HttpPcmStreamSourceTest]'s identical multi-cycle pin.
     */
    @Test
    fun `multiple failed opens do not accumulate registry entries`() {
        val baseline = registry.size()

        repeat(10) {
            server.enqueue(MockResponse().setBody("x").setResponseCode(200))
            val stream = openStream()
            val source = HttpFlacStreamSource(stream, registry)
            try {
                source.open()
            } catch (_: IllegalStateException) {
                // expected in JVM test runner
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

    /**
     * TA1 (what tested): Opens a [NetworkInputStream] against a MockWebServer response
     *   carrying `Content-Type: audio/flac`; constructs [HttpFlacStreamSource] over it
     *   WITHOUT calling [HttpFlacStreamSource.open]; asserts
     *   [HttpFlacStreamSource.observedContentType] equals `"audio/flac"`.
     *
     * TA2 (user-observable): The transcoding-detection surface (Diagnostics screen,
     *   refusal messaging) reports the server's actual declared Content-Type for a
     *   libFLAC-routed network track, exactly as it already does for the ffmpeg-routed
     *   sibling — no decoder-choice-dependent gap in what a user sees when a stream is
     *   refused.
     *
     * TA3 (semantics): Preserves the delegation contract this getter shares with
     *   [HttpPcmStreamSource.observedContentType] — both delegate to the SAME
     *   [NetworkInputStream.observedContentType], settled at HTTP GET time, independent
     *   of decoder open.
     */
    @Test
    fun `observedContentType is delegated from NetworkInputStream`() {
        server.enqueue(
            MockResponse()
                .setBody("data")
                .setResponseCode(200)
                .addHeader("Content-Type", "audio/flac"),
        )
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success)
        val stream = outcome.stream
        val source = HttpFlacStreamSource(stream, registry)
        assertEquals("audio/flac", source.observedContentType)
        stream.close()
    }

    /**
     * TA1 (what tested): Opens a plain 200-response [NetworkInputStream] (no Range
     *   involved); constructs [HttpFlacStreamSource] over it; asserts
     *   [HttpFlacStreamSource.rangeUnsupported] is `false`.
     *
     * TA2 (user-observable): Before any seek has been attempted, the "Range seeking"
     *   diagnostics row for a libFLAC-routed network track shows the honest default
     *   (supported-until-proven-otherwise) — matching the ffmpeg sibling's identical
     *   pre-seek default, so a user comparing two tracks routed through different
     *   decoders never sees a decoder-dependent inconsistency.
     *
     * TA3 (semantics): Preserves the delegation contract this getter shares with
     *   [HttpPcmStreamSource.rangeUnsupported] — both delegate to the SAME
     *   [NetworkInputStream.rangeUnsupported], which only flips true after an observed
     *   200-fallback on a Range request (I34).
     */
    @Test
    fun `rangeUnsupported is delegated from NetworkInputStream`() {
        val stream = openStream()
        val source = HttpFlacStreamSource(stream, registry)
        assertEquals(false, source.rangeUnsupported)
        stream.close()
    }
}
