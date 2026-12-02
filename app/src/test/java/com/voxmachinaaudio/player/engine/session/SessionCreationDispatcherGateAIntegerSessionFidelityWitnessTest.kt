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

package com.voxmachinaaudio.player.engine.session

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.PowerManager
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * Rite of the Unbrokered Byte, Gate A cure wave (W-2) — render-site test #3 of
 * the §9 mandate. `memory/proposed/campaign_rite_of_the_unbrokered_byte.md`
 * §3/§9.
 *
 * Proves that [SessionCreationDispatcher.tryBuildIntegerSession]'s HTTP arm —
 * sibling of [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.tryBuildIntegerPipelineForPrewarm]
 * (proven in [com.voxmachinaaudio.player.engine.queue.QueueEventBridgeGateAIntegerPrewarmFidelityWitnessTest])
 * — actually enforces [com.voxmachinaaudio.player.network.util.FidelityWitness]'s
 * two legs once threaded through the same `req.mimeType`/`req.serverDeclaredTranscode`
 * → `NetworkInputStream.open` path (SessionCreationDispatcher.kt:4401).
 *
 * ## Testing approach
 *
 * `sun.misc.Unsafe.allocateInstance` + reflection, same idiom as the two
 * sibling render-site files. [SessionCreationDispatcher] is `internal` and
 * co-package with this test, so no visibility widening was needed.
 *
 * `tryBuildIntegerSession`'s `isHttpUri` branch (SessionCreationDispatcher.kt:4391-4448)
 * reads, before it ever reaches the refusal-or-open point:
 * - `orchestrator()?.request()` (line 4382) — a constructor-injected
 *   `() -> OneFilePlaybackOrchestrator?` lambda field.
 * - `prewarmSourceMetadata()` (line 4366, falls back to `orchestrator()?.sourceMetadata()`)
 *   — a constructor-injected `() -> SourceMetadata?` lambda field.
 * - `appContext.applicationContext as? VoxMachinaApplication` (line 4392) — same
 *   Robolectric requirement as the two sibling files.
 *
 * It never dereferences `device`/`connection`/`profile`/`spec`/`wakeLock`/
 * `sourceSampleRateHz`/`targetFrames`/`digitalVolumeEnabled`/`channelBalanceLeftDb`/
 * `channelBalanceRightDb` on this arm before the refusal-or-open point (confirmed
 * by direct source read, SessionCreationDispatcher.kt:4382-4448) — so those
 * params are supplied as bare `Unsafe`-allocated stubs
 * ([UsbDevice]/[UsbDeviceConnection]/[PowerManager.WakeLock]) or trivial real
 * values ([DescriptorProfile]/[StreamSpec] are plain data classes; `0`/`0f`
 * primitives) purely to satisfy the method signature.
 *
 * [OneFilePlaybackOrchestrator] is itself bare-`Unsafe`-allocated (its
 * `request`/`sourceMetadata` are private `var` fields written via reflection
 * — `request()`/`sourceMetadata()` are trivial getters, `PlaybackSourceResolver`
 * is never touched on this path).
 *
 * Refusal is witnessed via [ShadowLog] exactly as in the QueueEventBridge
 * integer-prewarm sibling: the production code logs
 * `"Integer session: transcoding refused (advertised=..., observed=...)"` on
 * the [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.TranscodingRefused]
 * branch (SessionCreationDispatcher.kt:4442-4447).
 *
 * ## Coverage
 *
 * - Leg 1 (declared-transcode, zero-I/O): `serverDeclaredTranscode = true` →
 *   `null` returned, refusal logged, zero HTTP requests
 *   (INV-ZERO-IO-REFUSAL-PRESERVED).
 * - Leg 2 (header-MIME mismatch): a real HTTP round-trip whose `Content-Type`
 *   contradicts `req.mimeType` → `null` returned, refusal logged with the
 *   observed/advertised pair.
 * - Negative control: matching MIME + no declared transcode → both witness
 *   legs pass, the method proceeds to `HttpIntegerStreamSource.open()`, which
 *   fails for the SAME unrelated, expected reason documented in the
 *   QueueEventBridge sibling file (`FfmpegNativeBridge.isAvailable() == false`
 *   under plain-JVM unit tests) — caught internally, `null` returned. This
 *   test proves NEITHER witness leg fired, not that a session was built.
 *
 * ## Documented carry (NOT covered here — see Fabrication report)
 *
 * [SessionCreationDispatcher.tryBuildIntegerSession]'s SIBLING DSD→PCM
 * cold-start arm (this same method, further down, SessionCreationDispatcher.kt:3607
 * in the surrounding class — the "genuinely disproportionate" carry named in
 * this cure wave's dispatch) remains untested: it requires the full
 * `SessionCreationContext`/UAC scan-result assembly beyond what this arm's
 * refusal path reads, and is deferred to an explicit Regent scope ruling.
 * This file and its two siblings ([com.voxmachinaaudio.player.engine.queue.QueueEventBridgeGateAFidelityWitnessTest],
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridgeGateAIntegerPrewarmFidelityWitnessTest])
 * are the three sites the W-1/W-2 cure wave proves executably; that DSD-cold-arm
 * carry is the ONLY remaining unproven render site.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionCreationDispatcherGateAIntegerSessionFidelityWitnessTest {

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

    private fun allocateBareOrchestrator(request: OneFilePlaybackRequest): OneFilePlaybackOrchestrator {
        val orch = unsafe.allocateInstance(OneFilePlaybackOrchestrator::class.java) as OneFilePlaybackOrchestrator
        val requestField = OneFilePlaybackOrchestrator::class.java.getDeclaredField("request")
            .also { it.isAccessible = true }
        requestField.set(orch, request)
        return orch
    }

    private fun allocateBareDispatcher(request: OneFilePlaybackRequest): SessionCreationDispatcher {
        val dispatcher = unsafe.allocateInstance(SessionCreationDispatcher::class.java) as SessionCreationDispatcher

        val appContextField = SessionCreationDispatcher::class.java.getDeclaredField("appContext")
            .also { it.isAccessible = true }
        appContextField.set(dispatcher, RuntimeEnvironment.getApplication())

        val orchestrator = allocateBareOrchestrator(request)
        val orchestratorField = SessionCreationDispatcher::class.java.getDeclaredField("orchestrator")
            .also { it.isAccessible = true }
        orchestratorField.set(dispatcher, { orchestrator })

        // §"Testing approach": tryBuildIntegerSession's own line 4383 is
        // `prewarmSourceMetadata() ?: orchestrator()?.sourceMetadata() ?: return null`
        // — a SECOND pre-refusal-path read this recipe's device/connection/
        // profile/spec claim does not cover. Left null (as Logis's recipe
        // implied), the method returns null via THIS line before ever
        // reaching isHttpUri, which is why the first pass at this test
        // produced zero log lines on every leg. A non-null fake here is
        // required for the refusal path to be reached at all.
        val prewarmSourceMetadataField = SessionCreationDispatcher::class.java.getDeclaredField("prewarmSourceMetadata")
            .also { it.isAccessible = true }
        prewarmSourceMetadataField.set(dispatcher, { fakeSourceMeta() })

        return dispatcher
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

    private fun bareUsbDevice(): UsbDevice =
        unsafe.allocateInstance(UsbDevice::class.java) as UsbDevice

    private fun bareUsbDeviceConnection(): UsbDeviceConnection =
        unsafe.allocateInstance(UsbDeviceConnection::class.java) as UsbDeviceConnection

    private fun bareWakeLock(): PowerManager.WakeLock =
        unsafe.allocateInstance(PowerManager.WakeLock::class.java) as PowerManager.WakeLock

    private fun fakeDescriptorProfile(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 294,
        sampleRates = setOf(44_100),
    )

    private fun fakeStreamSpec(): StreamSpec = StreamSpec(
        sampleRateHz = 44_100,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 294,
    )

    private val tryBuildIntegerSessionMethod: Method by lazy {
        SessionCreationDispatcher::class.java.getDeclaredMethod(
            "tryBuildIntegerSession",
            UsbDevice::class.java,
            UsbDeviceConnection::class.java,
            DescriptorProfile::class.java,
            StreamSpec::class.java,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            PowerManager.WakeLock::class.java,
            Boolean::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            com.voxmachinaaudio.player.common.FidelityPolicy::class.java,
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
        ).also { it.isAccessible = true }
    }

    private fun invokeTryBuildIntegerSession(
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
        val dispatcher = allocateBareDispatcher(request)
        return tryBuildIntegerSessionMethod.invoke(
            dispatcher,
            bareUsbDevice(),
            bareUsbDeviceConnection(),
            fakeDescriptorProfile(),
            fakeStreamSpec(),
            44_100,
            0L,
            bareWakeLock(),
            false,
            0f,
            0f,
            com.voxmachinaaudio.player.common.FidelityPolicy.BIT_PERFECT,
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
        val result = invokeTryBuildIntegerSession(
            server.url("/track.flac").toString(),
            advertisedMimeType = "audio/flac",
            serverDeclaredTranscode = true,
        )

        assertNotPossible("Declared-transcode refusal must return IntegerAssembly.NotPossible", result)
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

        val result = invokeTryBuildIntegerSession(
            server.url("/track.flac").toString(),
            advertisedMimeType = "audio/flac",
            serverDeclaredTranscode = false,
        )

        assertNotPossible("Header-mismatch refusal must return IntegerAssembly.NotPossible", result)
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

        // Both FidelityWitness legs pass cleanly here, so the method proceeds
        // to HttpIntegerStreamSource.open(), which fails for the UNRELATED,
        // expected reason documented in this file's class KDoc
        // (FfmpegNativeBridge.isAvailable() == false under plain-JVM unit
        // tests) — caught internally and returned as null. This test proves
        // NEITHER witness leg fired, not that a session was built.
        val result = invokeTryBuildIntegerSession(
            server.url("/track.flac").toString(),
            advertisedMimeType = "audio/flac",
            serverDeclaredTranscode = false,
        )

        assertNotPossible("Native FFmpeg is unavailable under plain-JVM tests, so no session is built", result)
        assertFalse(
            "No refusal expected for a matching, non-declared-transcode response — got: ${ShadowLog.getLogs().map { it.msg }}",
            logsContain("transcoding refused"),
        )
        assertTrue(
            "Expected the documented native-unavailability failure log line, got: ${ShadowLog.getLogs().map { it.msg }}",
            logsContain("Integer session network source open failed"),
        )
        assertEquals(
            "Leg 2 requires the response headers, so exactly one request must land",
            1,
            server.requestCount,
        )
    }

    /**
     * Rite of the Single Lifecycle B2: `tryBuildIntegerSession` returns the sealed
     * `IntegerAssembly` (`Assembled` / `Superseded` / `NotPossible`) instead of a
     * nullable — a refusal is the `NotPossible` object. The type is private to the
     * dispatcher, so the reflective harness identifies it by simple class name.
     */
    private fun assertNotPossible(message: String, result: Any?) {
        assertNotNull("$message (got null — the helper no longer returns a nullable)", result)
        assertEquals(message, "NotPossible", result!!.javaClass.simpleName)
    }
}
