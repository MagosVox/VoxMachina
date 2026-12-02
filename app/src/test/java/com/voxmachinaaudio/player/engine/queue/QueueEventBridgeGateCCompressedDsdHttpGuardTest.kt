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

import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Rite of the Unbrokered Byte, Gate C — the compressed-DSD HTTP-arm guard in
 * [QueueEventBridge.buildDsdStreamPayload].
 *
 * The HTTP arm constructs [com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource]
 * DIRECTLY (WL-13 — no `chooseDsdByteSource` dispatch), which reads the payload
 * as RAW interleaved DSD bytes. Compressed variants (`DST ` — now classifiable
 * over HTTP via the Gate C DFF probe reroute — and `WVDSD`) require the native
 * decoders the local arm dispatches to, which take a detached FD a forward HTTP
 * stream cannot supply. Feeding compressed bytes to the raw reader would be
 * silent corruption; the guard refuses TYPED
 * ([ProbeFailureReason.UnsupportedContainerVariant]) with zero HTTP I/O.
 *
 * Same bare-`Unsafe` idiom as [QueueEventBridgeGateAFidelityWitnessTest] (see
 * its KDoc for why this reaches the private method without an Android Context).
 *
 * **Coda of the Even Interval, F5 (attestation refresh).** Wide Measure appended `wideOutputTargetSnapshot` to the payload builders and gave the bridge two
 * constructor-default fields an `Unsafe` shell never receives. Repair, shell and reflection only: shell via ModulatedBuilderHarness.wideAutoShell(); buildDsdStreamPayload looked up and invoked with the trailing WideOutputTarget (AUTO). Every assertion is unchanged.
 * TA1/TA2/TA3 of each test below stand as written; the TA3 declared fake is the allocated shell, which carries NO Wide target (AUTO)
 * and exercises none: Wide-target behaviour stays covered by Wide Measure's own tests.
 */
class QueueEventBridgeGateCCompressedDsdHttpGuardTest {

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
        val scopeField = QueueEventBridge::class.java.getDeclaredField("scope")
            .also { it.isAccessible = true }
        scopeField.set(bridge, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        return bridge
    }

    private fun lastDsdParseFailureOf(bridge: QueueEventBridge): ProbeFailureReason? {
        val field = QueueEventBridge::class.java.getDeclaredField("lastDsdParseFailure")
            .also { it.isAccessible = true }
        return field.get(bridge) as ProbeFailureReason?
    }

    /**
     * The cold-start-owned failure sink, obtained from the bridge itself (Rite of the Doubted
     * Tongue, G2B: `buildDsdStreamPayload` takes its sink as a required parameter, and the
     * cold-start door is the lane that stamps `lastDsdParseFailure`).
     */
    @Suppress("UNCHECKED_CAST")
    private fun coldStartSink(
        bridge: QueueEventBridge,
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
    ): (ProbeFailureReason) -> Unit =
        QueueEventBridge::class.java.getDeclaredMethod(
            "coldStartFailureSink",
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
        ).also { it.isAccessible = true }.invoke(bridge, openGuard) as (ProbeFailureReason) -> Unit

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

    private val buildDsdStreamPayloadMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "buildDsdStreamPayload",
            String::class.java,
            DsdStreamInfo::class.java,
            Int::class.javaPrimitiveType,
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            // Rite of the Doubted Tongue, G2B: the required failureSink parameter.
            Function1::class.java,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
        ).also { it.isAccessible = true }
    }

    /**
     * TA1 (what tested): Calls the DSD payload builder reflectively with a DST-compressed stream description
     *   over an HTTP address and the cold-start failure sink; asserts a null payload, an
     *   unsupported-container reason in the failure field, and zero requests to the server.
     * TA2 (user-observable): A DST-compressed DSD album on a server is refused with the plain
     *   not-supported-over-a-network reason; it is never fetched and played as if it were uncompressed DSD,
     *   so the listener never hears garbled audio.
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate C (compressed DSD never reaches the raw
     *   HTTP reader; typed refusal, zero I/O); setup re-cut for Rite of the Doubted Tongue G2B's required
     *   failureSink parameter (cold-start sink, so the field read-back still observes the refusal).
     */
    @Test
    fun `DST-compressed classification on the HTTP arm refuses typed with zero HTTP requests`() {
        // No response enqueued — the guard must fire before any Call is constructed.
        val bridge = allocateBareBridge()

        val result = buildDsdStreamPayloadMethod.invoke(
            bridge,
            server.url("/track.dff").toString(),
            dstStreamInfo(),
            2_822_400,
            null,
            null,
            null,
            false,
            coldStartSink(bridge), com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )

        assertEquals("guard must refuse (null payload)", null, result)
        val reason = lastDsdParseFailureOf(bridge)
        assertTrue(
            "expected UnsupportedContainerVariant recorded (typed, honest — never silent " +
                "corruption via the raw HttpDsdByteSource reader), got $reason",
            reason is ProbeFailureReason.UnsupportedContainerVariant,
        )
        assertEquals(
            "the guard is zero-I/O: it fires on classification truth already in hand",
            0,
            server.requestCount,
        )
    }
}
