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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Rite of the Unbrokered Byte, Gate A cure wave (W-2) — render-site test #2 of
 * the §9 mandate ("coverage across ALL render sites, not only the resolver
 * path"). `memory/proposed/campaign_rite_of_the_unbrokered_byte.md` §3/§9.
 *
 * Proves that [QueueEventBridge.tryBuildIntegerPipelineForPrewarm]'s HTTP arm
 * — the integer (FLAC/FFmpeg AVIO) prewarm builder, sibling of
 * [QueueEventBridge.buildDsdStreamPayload] (proven in
 * [QueueEventBridgeGateAFidelityWitnessTest]) — actually enforces
 * [com.voxmachinaaudio.player.network.util.FidelityWitness]'s two legs
 * once threaded through the SAME `request.mimeType`/`request.serverDeclaredTranscode`
 * → `NetworkInputStream.open` path.
 *
 * ## Testing approach
 *
 * Same bare-instance idiom as [QueueEventBridgeGateAFidelityWitnessTest]:
 * `sun.misc.Unsafe.allocateInstance` + reflection. The ONE extra requirement
 * versus that file's DSD arm is that this HTTP arm reads
 * `appContext.applicationContext as? VoxMachinaApplication` for `VoxMachinaApplication.networkModule`
 * (QEB:3997-4002) before it will even attempt the network open — so this class
 * is [RobolectricTestRunner]-driven and injects the `appContext` field with
 * [RuntimeEnvironment.getApplication] (the manifest's `.VoxMachinaApplication`
 * application class runs its real `onCreate`, which populates `networkModule`;
 * same idiom as [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacadeTest]).
 * `VoxNetworkModule.streamingClient` (the actual client the HTTP arm dispatches
 * through) is a plain top-level object — no additional wiring needed to reach
 * the [MockWebServer].
 *
 * Because this method has no equivalent of `buildDsdStreamPayload`'s
 * `lastDsdParseFailure` field (a DSD-only carrier), refusal is witnessed
 * instead via [ShadowLog] — the production code logs
 * `"Integer prewarm: transcoding refused (advertised=..., observed=...)"` on
 * the SAME [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused]
 * branch this file's Leg 1/Leg 2 exercise (QEB:4032-4037). Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporterTest]'s
 * own `ShadowLog`-under-Robolectric idiom for inspecting captured log output.
 *
 * ## Coverage
 *
 * - Leg 1 (declared-transcode, zero-I/O): `serverDeclaredTranscode = true` →
 *   `null` returned, refusal logged, **and** the MockWebServer never receives
 *   a request (INV-ZERO-IO-REFUSAL-PRESERVED).
 * - Leg 2 (header-MIME mismatch): a real HTTP round-trip whose `Content-Type`
 *   contradicts `request.mimeType` → `null` returned, refusal logged with the
 *   observed/advertised pair.
 * - Negative control: matching MIME + no declared transcode → the witness
 *   passes cleanly and the method proceeds to `HttpIntegerStreamSource.open()`,
 *   which fails for an entirely DIFFERENT, expected reason under a plain-JVM
 *   unit test: `FfmpegNativeBridge.isAvailable()` is `false` (no native
 *   `.so` on the JVM unit-test classpath — `System.loadLibrary` throws
 *   `UnsatisfiedLinkError`, caught by `FfmpegNativeBridge.ensureLoaded`'s own
 *   `runCatching`, HttpIntegerStreamSource.kt:151-158), so the method's own
 *   `catch (e: Exception)` swallows a clean `IllegalStateException` and
 *   returns `null` — never a native crash. What this test actually proves is
 *   that NEITHER witness leg fired (no "transcoding refused" log line) before
 *   that unrelated native-unavailability failure, and that Leg 2's HTTP
 *   round-trip did land (a leg that fired zero-I/O would prove nothing about
 *   Leg 2 specifically).
 *
 * ## Documented carries (NOT covered here — see Fabrication report)
 *
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]'s
 * DSD→PCM cold-start arm (QEB-sibling call at SessionCreationDispatcher.kt:3607)
 * remains a genuine harness-infeasible carry — a deep instance method
 * requiring full `SessionCreationContext`/`UsbDevice`/`UsbDeviceConnection`
 * assembly beyond the refusal path's own reads, matching the pre-existing
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherTest]
 * precedent that this class's instance methods aren't JVM-unit-testable —
 * pending an explicit Regent scope ruling. `tryBuildIntegerSession`'s OWN
 * HTTP arm (the sibling of the arm proven here) is instead proven directly in
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherGateAIntegerSessionFidelityWitnessTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeGateAIntegerPrewarmFidelityWitnessTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        ShadowLog.reset()
    }

    @After
    fun tearDown() {
        server.shutdown()
        ShadowLog.reset()
    }

    private fun allocateBareBridge(): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        val scopeField = QueueEventBridge::class.java.getDeclaredField("scope")
            .also { it.isAccessible = true }
        scopeField.set(bridge, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        QueueEventBridge::class.java.getDeclaredField("passagePublishLock")
            .also { it.isAccessible = true }.set(bridge, Any())
        val appContextField = QueueEventBridge::class.java.getDeclaredField("appContext")
            .also { it.isAccessible = true }
        appContextField.set(bridge, RuntimeEnvironment.getApplication())
        return bridge
    }

    private fun fakeSourceMeta(): SourceMetadata = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 44_100,
        bitDepth = 16,
        channelCount = 2,
        durationMs = null,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = null,
    )

    private val tryBuildIntegerPipelineForPrewarmMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "tryBuildIntegerPipelineForPrewarm",
            OneFilePlaybackRequest::class.java,
            SourceMetadata::class.java,
            String::class.java,
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
        ).also { it.isAccessible = true }
    }

    private fun invokeTryBuildIntegerPipelineForPrewarm(
        bridge: QueueEventBridge,
        url: String,
        advertisedMimeType: String?,
        serverDeclaredTranscode: Boolean,
    ): Any? {
        val request = OneFilePlaybackRequest(
            uriString = url,
            displayName = "track",
            mimeType = advertisedMimeType,
            serverDeclaredTranscode = serverDeclaredTranscode,
        )
        return tryBuildIntegerPipelineForPrewarmMethod.invoke(
            bridge,
            request,
            fakeSourceMeta(),
            null,
            null,
        )
    }

    private fun logsContain(needle: String): Boolean =
        ShadowLog.getLogs().any { it.msg?.contains(needle) == true }

    // ========================================================================
    // Leg 1 — declared-transcode, zero-I/O
    // ========================================================================

    @Test
    fun `serverDeclaredTranscode true refuses and issues zero HTTP requests`() {
        val bridge = allocateBareBridge()

        val result = invokeTryBuildIntegerPipelineForPrewarm(
            bridge,
            server.url("/track.flac").toString(),
            advertisedMimeType = "audio/flac",
            serverDeclaredTranscode = true,
        )

        assertNull("Declared-transcode refusal must return null", result)
        assertTrue(
            "Expected a transcoding-refused log line, got: ${ShadowLog.getLogs().map { it.msg }}",
            logsContain("transcoding refused"),
        )
        assertEquals(
            "Zero HTTP I/O: FidelityWitness Leg 1 must refuse before client.newCall",
            0,
            server.requestCount,
        )
    }

    // ========================================================================
    // Leg 2 — header-MIME mismatch
    // ========================================================================

    @Test
    fun `header MIME mismatch refuses carrying advertised and observed`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/mpeg")
                .setBody("not-flac-bytes"),
        )
        val bridge = allocateBareBridge()

        val result = invokeTryBuildIntegerPipelineForPrewarm(
            bridge,
            server.url("/track.flac").toString(),
            advertisedMimeType = "audio/flac",
            serverDeclaredTranscode = false,
        )

        assertNull("Header-mismatch refusal must return null", result)
        assertTrue(
            "Expected a transcoding-refused log line carrying advertised/observed, got: ${ShadowLog.getLogs().map { it.msg }}",
            logsContain("transcoding refused (advertised=audio/flac, observed=audio/mpeg)"),
        )
        assertEquals(
            "Leg 2 requires the response headers, so exactly one request must land",
            1,
            server.requestCount,
        )
    }

    // ========================================================================
    // Negative control — matching MIME, no declared transcode
    // ========================================================================

    @Test
    fun `matching MIME and no declared transcode records no refusal`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("flac-bytes"),
        )
        val bridge = allocateBareBridge()

        // Both FidelityWitness legs pass cleanly here, so the method proceeds
        // to HttpIntegerStreamSource.open(), which fails for the UNRELATED,
        // expected reason documented in this file's class KDoc
        // (FfmpegNativeBridge.isAvailable() == false under plain-JVM unit
        // tests) — caught internally and returned as null. This test proves
        // NEITHER witness leg fired, not that the pipeline was built.
        val result = invokeTryBuildIntegerPipelineForPrewarm(
            bridge,
            server.url("/track.flac").toString(),
            advertisedMimeType = "audio/flac",
            serverDeclaredTranscode = false,
        )

        assertNull("Native FFmpeg is unavailable under plain-JVM tests, so no pipeline is built", result)
        assertFalse(
            "No refusal expected for a matching, non-declared-transcode response — got: ${ShadowLog.getLogs().map { it.msg }}",
            logsContain("transcoding refused"),
        )
        assertTrue(
            "Expected the documented native-unavailability failure log line, got: ${ShadowLog.getLogs().map { it.msg }}",
            logsContain("Integer prewarm network source open failed"),
        )
        assertEquals(
            "Leg 2 requires the response headers, so exactly one request must land",
            1,
            server.requestCount,
        )
    }
}
