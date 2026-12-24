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

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import com.voxmachinaaudio.player.audio.NativeUsbByteSink
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageHost
import com.voxmachinaaudio.player.engine.session.PassageSeam
import com.voxmachinaaudio.player.engine.session.PassageState
import com.voxmachinaaudio.player.engine.session.PassageStretchPlan
import com.voxmachinaaudio.player.engine.session.ScriptedUsbDeviceConnectionShadow
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.beatsOf
import com.voxmachinaaudio.player.engine.session.fillUnstubbedSeams
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** The native sink answering as an open reservoir transport, the one fact the arm asks of it that the JVM lacks. */
@Implements(className = "com.voxmachinaaudio.player.audio.NativeUsbByteSink", isInAndroidSdk = false)
class ReservoirTransportSinkShadow {
    @Implementation
    fun transportStrategy(): Int = 1
}

/**
 * The bridge's real boundary placement over a real (never started) session and a real host holding under a beat-match
 * plan. RIG: the allocated bridge shell with a real queue and coordinator; the callback the drain swap is handed is
 * built by the bridge's own builder and invoked as the swap would; an integer payload is named so that no resampler
 * gate stands between the commit and the placement. Declared fakes: the shell's lambdas, the sink's transport answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [ScriptedUsbDeviceConnectionShadow::class, ReservoirTransportSinkShadow::class],
    instrumentedPackages = ["com.voxmachinaaudio.player.audio"],
)
class QueueEventBridgeBeatPlacementTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private val rate = 44_100
    private val declaredA = 200_000L
    private val declaredB = 300_000L

    private class SilentSource : PcmFloatSource {
        override val sampleRateHz = 44_100
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }

    private fun session(): PacedStreamingSession {
        val iface: UsbInterface = ReflectionHelpers.callConstructor(
            UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(String::class.java, "AS"),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
        )
        val device: UsbDevice = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(iface))
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val profile = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3,
            bitResolution = 24, maxPacketSize = 294, sampleRates = setOf(rate), isUac1 = true,
            endpointSamplingFreqControl = true,
        )
        val spec = StreamSpec(
            sampleRateHz = rate, channelCount = 2, subslotSize = 3, bitResolution = 24,
            payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 294,
        )
        return PacedStreamingSession(
            device = device, connection = connection, profile = profile, spec = spec,
            source = SilentSource(), sink = NativeUsbByteSink(), targetFrames = declaredA,
            wakeLock = null, postSetCurDelayOverrideMs = 0L,
        ).also { it.policyClassifiedUnder = FidelityPolicy.WIDE }
    }

    private fun field(target: Any, clazz: Class<*>, name: String) = clazz.getDeclaredField(name).also { it.isAccessible = true }

    private fun track(id: Long) = OneFilePlaybackRequest(id = id, uriString = "file:///$id.flac", displayName = "$id")

    /** [levelA] then [levelB] are the two normalization reads the placement makes. */
    private inner class Rig(levelA: Float = 1f, levelB: Float = 1f) {
        val a = track(1L)
        val b = track(2L)
        val queue = QueueManager(listOf(a, b, track(3L)))
        val coordinator = PlaybackQueueCoordinator(queue)
        val session = session()
        val host = PassageHost(2, PassageSeam.RIG_CHUNK, rate).also { it.chainBusy = false }
        val bridge = ModulatedBuilderHarness.wideShell()
        val h: Int

        init {
            assertTrue(queue.advanceTo(b))
            val idB = queue.currentEntryId()
            assertTrue(queue.advanceTo(a))

            fillUnstubbedSeams(bridge, QueueEventBridge::class.java)
            fun set(name: String, value: Any?) = field(bridge, QueueEventBridge::class.java, name).set(bridge, value)
            for (hook in listOf("onDrainSwapSourceAdvanced", "stageNormalizationAround", "onNormalizationBoundaryPushed", "onTemperedJoin")) set(hook, null)
            set("stagedDrainExtension", AtomicReference<Any?>(null))
            set("queueManager", queue)
            set("queueCoordinator", coordinator)
            set("queueLock", Any())
            set("cancellationEpoch", AtomicInteger(0))
            set("pendingTransitionCount", AtomicInteger(0))
            set("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
            val ignore: (Any?) -> Unit = {}
            for (name in listOf("setActiveTrackUriString", "setActiveTrackServerId", "setActiveTrackMimeType", "setActiveTrackServerDeclaredTranscode", "setSessionDescription")) set(name, ignore)
            set("getActiveSession", { session })
            set("getCurrentRegimeSelection", { null })
            set("getActiveFidelityPolicy", { FidelityPolicy.WIDE })
            set("getReplayGainDbForHvc", { 0f })
            val levels = ArrayDeque(listOf(levelA, levelB))
            set("getPassageLevelLinear", { levels.removeFirst() })
            set("getPassageNormalizationOnWire", { false })
            set("underPassageNormLock", { body: () -> Unit -> body() })
            set("getLeadingHardwareSnapshot", { null })

            session.passageHost = host
            val config = PassageSeam.configFor(2L * rate, rate, seconds = 2, nextId = idB!!).copy(
                outgoingDurationFrames = declaredA, nextDurationFrames = declaredB,
                beats = beatsOf(0.5, 0.0, 0.525, 0.0),
            )
            assertTrue(host.engage(config, 1_000_000 * 6, 6, declaredA))
            h = host.plannedStretch!!.heldFrames
            val buf = FloatArray(PassageSeam.RIG_CHUNK * 2)
            var fed = 0
            while (fed < h + PassageSeam.RIG_CHUNK) {
                host.process(buf, PassageSeam.RIG_CHUNK)
                fed += PassageSeam.RIG_CHUNK
            }
            assertEquals(h, host.heldFrames)
        }

        fun commit() {
            val build = QueueEventBridge::class.java.declaredMethods.single { it.name == "buildDrainSwapCommit" }
                .also { it.isAccessible = true }
            val payload = unsafe.allocateInstance(SessionPayload.IntegerPayload::class.java)
            @Suppress("UNCHECKED_CAST")
            val callback = build.invoke(
                bridge, session, 0, false, a, null, b.displayName, b, coordinator.currentGeneration.get(), payload,
                ModulatedBuilderHarness.meta(), null, null, null,
            ) as (Long) -> Unit
            callback(declaredB)
        }

        fun targetFrames(): Long =
            (field(session, PacedStreamingSession::class.java, "_targetFrames").get(session) as java.util.concurrent.atomic.AtomicLong).get()
    }

    /**
     * TA1: the commit of a swap while the host holds h of A under a plan; asserts the host is mixing, the session's
     *   target is A - h + B, the mix marker runs from the written cursor over the span (not h), and the pending
     *   transition carries the stretch and h.
     * TA2: after a matched crossfade the track ends where it should, and the screens show the crossfade for as long as
     *   it is heard.
     * TA3: local contract: the target loses the held frames consumed, the marker covers the frames produced.
     */
    @Test
    fun `a planned placement moves the target by h and marks the span`() {
        val r = Rig()
        val span = PassageStretchPlan.spanFor(r.h.toLong(), 1.05).toInt()
        assertTrue("the two differ", span != r.h)
        r.commit()
        assertEquals(PassageState.MIX, r.host.state)
        assertEquals(declaredA - r.h + declaredB, r.targetFrames())
        assertEquals(0L, r.session.passageMixStartFrames)
        assertEquals(span.toLong(), r.session.passageMixEndFrames)
        val stretch = r.bridge.pendingTransitions.single().passageStretch!!
        assertEquals(1.05, stretch.stretch, 1e-12)
        assertEquals(r.h, stretch.heldFrames)
    }

    /**
     * TA1: the same commit with the chain busy at the arm; asserts the host is mixing at once, the target is A - h + B,
     *   the marker covers the h held frames and the pending transition carries no stretch.
     * TA2: a match that no longer holds at the last moment costs the listener the match, not the crossfade.
     * TA3: local contract: a stale plan is dropped and the placement takes the unmatched mix.
     */
    @Test
    fun `a voided plan places the boundary unmatched`() {
        val r = Rig()
        r.host.chainBusy = true
        r.commit()
        assertEquals(PassageState.MIX, r.host.state)
        assertNull(r.bridge.pendingTransitions.single().passageStretch)
        assertEquals(declaredA - r.h + declaredB, r.targetFrames())
        assertEquals(0L, r.session.passageMixStartFrames)
        assertEquals(r.h.toLong(), r.session.passageMixEndFrames)
    }


    /**
     * TA1: the planned commit with the outgoing level at 1 and the incoming at 0.5; asserts the one normalization edge
     *   is queued at cut + span, marked as moved.
     * TA2: going into a quieter track, the level changes when the crossfade ends, not while the louder track still fades.
     * TA3: local contract: under a plan the edge follows the frames produced (span), not the frames held (h).
     */
    @Test
    fun `into a quieter track the edge moves to cut plus span`() {
        val r = Rig(levelA = 1f, levelB = 0.5f)
        val span = PassageStretchPlan.spanFor(r.h.toLong(), 1.05)
        r.commit()
        val edge = r.session.passageEdges.published.front!!
        assertEquals(r.session.passageMixStartFrames + span, edge.edgeFrames)
        assertTrue(edge.moved)
    }
}
