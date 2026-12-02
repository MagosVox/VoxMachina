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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Rite of the Unbrokered Byte, Gate C cure wave W-C1 (Scrutator P0) — the
 * compressed-DSD guard on [QueueEventBridge.buildDsdPrewarmPayload]'s
 * PCM-fallback HTTP arm.
 *
 * The arm constructs [com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource]
 * DIRECTLY, which reads the payload as RAW interleaved DSD bytes.
 * [com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource.openAndPosition]'s
 * compare-and-refuse self-witness checks channelCount/sampleRateHz/dataSize only,
 * so a genuinely DST-classified stream would PASS it and
 * [com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource] would decimate
 * DST-compressed frames as raw DSD — silent corruption. The guard refuses TYPED
 * ([com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant]
 * in the thrown message, per this arm's throw idiom) with ZERO HTTP I/O, before
 * any [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open].
 *
 * Same bare-`Unsafe` idiom as [QueueEventBridgeGateCCompressedDsdHttpGuardTest]
 * (which pins the sibling guard in `buildDsdStreamPayload`). The
 * `getDigitalVolumeEnabledLive` constructor lambda is the one extra field this
 * deeper entry point reads before the guard, injected via reflection.
 *
 * **Coda of the Even Interval, F5 (attestation refresh).** Wide Measure appended `wideOutputTargetSnapshot` to the payload builders and gave the bridge two
 * constructor-default fields an `Unsafe` shell never receives. Repair, shell and reflection only: shell via ModulatedBuilderHarness.wideAutoShell(); buildDsdPrewarmPayload looked up and invoked with the trailing WideOutputTarget (AUTO). Every assertion is unchanged.
 * TA1/TA2/TA3 of each test below stand as written; the TA3 declared fake is the allocated shell, which carries NO Wide target (AUTO)
 * and exercises none: Wide-target behaviour stays covered by Wide Measure's own tests.
 */
class QueueEventBridgeGateCCompressedDsdPrewarmGuardTest {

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
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun allocateBareBridge(): QueueEventBridge {
        val bridge = ModulatedBuilderHarness.wideAutoShell()
        QueueEventBridge::class.java.getDeclaredField("scope")
            .also { it.isAccessible = true }
            .set(bridge, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        // buildDsdPrewarmPayload reads the DV snapshot before anything else.
        val dvLambda: () -> Boolean = { false }
        QueueEventBridge::class.java.getDeclaredField("getDigitalVolumeEnabledLive")
            .also { it.isAccessible = true }
            .set(bridge, dvLambda)
        return bridge
    }

    private fun dstStreamInfo(): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 2,
        sampleCountPerChannel = 0L,
        dsdRate = DsdRate.DSD64,
        durationMs = 0L,
        blockSizePerChannel = 0,
        dataOffset = 100L,
        dataSize = 1_000_000L,
        interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
        bitOrder = DsdBitOrder.MSB_FIRST,
        compressionType = "DST ",
    )

    private fun dacSpec(): StreamSpec = StreamSpec(
        sampleRateHz = 44_100,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        payloadFormat = PayloadFormat.S32_LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 512,
    )

    private val buildDsdPrewarmPayloadMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "buildDsdPrewarmPayload",
            OneFilePlaybackRequest::class.java,
            StreamSpec::class.java,
            DsdStreamInfo::class.java,
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
            // Rite of the Doubted Tongue, G2B: the calling lane's name and its cancellation check.
            String::class.java,
            Function0::class.java,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
            java.lang.Boolean.TYPE,   // G2-B: joinPermitted
        ).also { it.isAccessible = true }
    }

    /**
     * TA1 (what tested): Calls the prewarm DSD payload helper reflectively with a DST-classified
     *   stream over HTTP and a no-op cancellation check; asserts it throws an
     *   [IllegalStateException] carrying the typed compressed-DSD refusal message, and that the
     *   server receives zero requests.
     * TA2 (user-observable): A DST-compressed DSD album on a server is refused with the plain
     *   "not supported over a network stream" reason when it is prepared ahead for the next
     *   track; it is never fetched, never decimated as if it were raw DSD, and never played as
     *   garbled audio.
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate C W-C1 (compressed DSD never
     *   reaches the raw HTTP reader) and Rite of the Doubted Tongue G2B item (b) (a refusal
     *   the DoP/Native builder reports is thrown by the prewarm helper, never retried as a
     *   decimator build). Since G2B the BUILDER leg's captured refusal throws first; the
     *   PCM-fallback arm's own guard remains as defense in depth, pinned by
     *   [com.voxmachinaaudio.player.audio.dsd.CompressedDsdGuardAndSelfWitnessSourceGrepTest].
     */
    @Test
    fun `DST-classified prewarm payload on the HTTP arm refuses typed with zero HTTP requests`() {
        // No response enqueued — the guard must fire before any Call is constructed.
        // (The buildDsdStreamPayload leg this entry point tries FIRST carries its own
        // sibling guard, already pinned zero-I/O by
        // QueueEventBridgeGateCCompressedDsdHttpGuardTest. Since G2B this entry point throws
        // that leg's captured refusal before it can reach the PCM-fallback arm, so a zero
        // requestCount proves the refusal came off classification truth already in hand.)
        val bridge = allocateBareBridge()
        val request = OneFilePlaybackRequest(
            uriString = server.url("/track.dff").toString(),
            displayName = "track.dff",
            mimeType = "audio/x-dff",
        )

        try {
            buildDsdPrewarmPayloadMethod.invoke(
                bridge, request, dacSpec(), dstStreamInfo(), null, "DSD prewarm", { }, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO, false,
            )
            fail("expected the PCM-fallback HTTP arm to refuse the DST-classified stream typed")
        } catch (e: InvocationTargetException) {
            val cause = e.cause
            assertTrue(
                "expected IllegalStateException (this arm's refusal idiom), got $cause",
                cause is IllegalStateException,
            )
            assertTrue(
                "refusal must carry the typed UnsupportedContainerVariant message, got: ${cause?.message}",
                cause?.message?.contains("Compressed DSD (DST)") == true,
            )
        }
        assertEquals(
            "the guard is zero-I/O: it fires on classification truth already in hand",
            0,
            server.requestCount,
        )
    }
}
