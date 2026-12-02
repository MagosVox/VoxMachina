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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback].
 *
 * Rite of the Sightless Decoder, Gate 2 §11.1 — integer-lane routing + the
 * libFLAC-first/ffmpeg-fallback reopen, shared by both HTTP integer-build call
 * sites (`SessionCreationDispatcher.tryBuildIntegerSession` /
 * `QueueEventBridge.tryBuildIntegerPipelineForPrewarm`).
 *
 * **Native constraint (same as every native-bridge JVM test in this codebase):**
 * neither libFLAC nor ffmpeg is loadable in the JVM test runner, so [HttpFlacIntegerStreamSource.open]
 * and [HttpIntegerStreamSource.open] both ALWAYS throw here. This does NOT make the
 * routing/fallback shape untestable — [flacNativeAvailable] is an injectable test
 * seam (mirrors [shouldRouteNetworkStreamToFlac]'s own [flacNativeAvailable] parameter)
 * that lets a test force the libFLAC arm to be ATTEMPTED, so the real, in-process
 * `open()` failure drives the reopen/fallback catch block exactly as a genuine
 * corrupt-frame libFLAC rejection would on device — the exactly-once reopen
 * plumbing and stream-lifecycle discipline are pinned honestly; the native decode
 * SUCCESS path itself is device-proof OWED (campaign doc §11.1 verify-point —
 * never fabricated here).
 */
class NetworkIntegerStreamRoutingTest {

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

    private fun openStream(contentType: String? = "audio/flac"): NetworkInputStream {
        val response = MockResponse().setBody("data").setResponseCode(200)
        if (contentType != null) response.addHeader("Content-Type", contentType)
        server.enqueue(response)
        val outcome = NetworkInputStream.open(url = server.url("/t.flac").toString(), client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    /**
     * TA1 (what tested): a non-FLAC [routingMimeType] never attempts the libFLAC
     *   arm at all — [reopenNetworkStream] is never invoked, and the function goes
     *   straight to the ffmpeg-only open (which fails in JVM — no native library —
     *   and the function returns null).
     * TA2 (user-observable): a non-FLAC network track's integer bypass never pays
     *   for a wasted libFLAC init attempt.
     * TA3 (semantics): [shouldRouteNetworkStreamToFlac]'s MIME gate is honored by
     *   this helper — `routeToFlac == false` short-circuits straight to
     *   [openFfmpegIntegerSource], the reopen closure is dead code on this path.
     */
    @Test
    fun `non-FLAC routing mime never attempts libFLAC arm and never invokes reopen`() {
        val stream = openStream(contentType = "audio/mpeg")
        var reopenCalls = 0

        val result = NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback(
            networkStream = stream,
            registry = registry,
            routingMimeType = "audio/mpeg",
            logTag = "test",
            flacNativeAvailable = true,
            openGuard = null,
            reopenNetworkStream = { reopenCalls++; null },
        )

        assertNull("ffmpeg unavailable in JVM — helper must return null", result)
        assertEquals("reopen must never fire on the non-FLAC arm", 0, reopenCalls)
    }

    /**
     * TA1 (what tested): a FLAC-eligible [routingMimeType] with [flacNativeAvailable]
     *   forced true attempts [HttpFlacIntegerStreamSource.open] — which throws (no
     *   native library in JVM) — and the catch block invokes [reopenNetworkStream]
     *   EXACTLY ONCE, never more.
     * TA2 (user-observable): a corrupt-frame libFLAC rejection on device must fall
     *   back to ffmpeg exactly once, never loop or lose the track (BD-I4).
     * TA3 (semantics): pins the reopen call-count invariant the campaign doc names
     *   "exactly-once: the reopen retries at most once" — a regression that called
     *   reopen twice (e.g. an accidental retry loop) fails this assertion.
     */
    @Test
    fun `FLAC-eligible routing attempts libFLAC then falls back to ffmpeg exactly once`() {
        val stream = openStream()
        var reopenCalls = 0

        val result = NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback(
            networkStream = stream,
            registry = registry,
            routingMimeType = "audio/flac",
            logTag = "test",
            flacNativeAvailable = true,
            openGuard = null,
            reopenNetworkStream = {
                reopenCalls++
                openStream() // fresh stream — also fails to open (ffmpeg unavailable in JVM)
            },
        )

        assertNull("ffmpeg unavailable in JVM even on the reopened stream — helper must return null", result)
        assertEquals("reopen must fire exactly once on a libFLAC open failure", 1, reopenCalls)
    }

    /**
     * TA1 (what tested): when [reopenNetworkStream] itself returns null (the
     *   caller's own network reopen failed — e.g. a second connect-timeout), the
     *   helper returns null immediately without a second reopen attempt.
     * TA2 (user-observable): a reopen-side network failure degrades cleanly —
     *   never an infinite retry ladder, never a crash.
     * TA3 (semantics): the `reopenNetworkStream() ?: return null` short-circuit —
     *   a regression that instead threw an NPE or looped fails this test.
     */
    @Test
    fun `reopen-side failure returns null without a second reopen attempt`() {
        val stream = openStream()
        var reopenCalls = 0

        val result = NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback(
            networkStream = stream,
            registry = registry,
            routingMimeType = "audio/flac",
            logTag = "test",
            flacNativeAvailable = true,
            openGuard = null,
            reopenNetworkStream = { reopenCalls++; null },
        )

        assertNull(result)
        assertEquals(1, reopenCalls)
    }

    @Test
    fun `registry returns to baseline after a total routing failure`() {
        val baseline = registry.size()
        val stream = openStream()

        NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback(
            networkStream = stream,
            registry = registry,
            routingMimeType = "audio/mpeg",
            logTag = "test",
            flacNativeAvailable = false,
            openGuard = null,
            reopenNetworkStream = { null },
        )

        assertEquals("No stream handle may leak on a total open failure", baseline, registry.size())
    }
}
