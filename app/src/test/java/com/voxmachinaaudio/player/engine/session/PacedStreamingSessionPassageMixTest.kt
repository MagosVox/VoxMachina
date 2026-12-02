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

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.UsbByteSink
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Rite of the Woven Passage, G1b-ii folds: the session's own writes of the mix span, EXECUTED on a REAL constructed
 * [PacedStreamingSession] (never started: construction and the two members under test touch no USB, no thread).
 * The private `disposePassage` is reached by reflection, as the session's four dispose blocks call it.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * Seams (declared): the Robolectric sdk-33 runner and the [UsbDevice] built by reflection, as
 * [PacedStreamingSessionStarvedSnapshotTest] builds them; the sink and source are inert fakes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ScriptedUsbDeviceConnectionShadow::class])
class PacedStreamingSessionPassageMixTest {

    private class InertSink : UsbByteSink {
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {}
        override fun notifySetCurResult(succeeded: Boolean) {}
        override fun write(buffer: PackedAudioBuffer) {}
        override fun close() {}
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()
    }

    private class InertSource : PcmFloatSource {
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
            bitResolution = 24, maxPacketSize = 294, sampleRates = setOf(44_100), isUac1 = true,
            endpointSamplingFreqControl = true,
        )
        val spec = StreamSpec(
            sampleRateHz = 44_100, channelCount = 2, subslotSize = 3, bitResolution = 24,
            payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 294,
        )
        return PacedStreamingSession(
            device = device, connection = connection, profile = profile, spec = spec,
            source = InertSource(), sink = InertSink(), targetFrames = 200_000L,
            wakeLock = null, postSetCurDelayOverrideMs = 0L,
        )
    }

    private fun dispose(s: PacedStreamingSession) {
        PacedStreamingSession::class.java.getDeclaredMethod("disposePassage", Boolean::class.javaPrimitiveType, com.voxmachinaaudio.player.engine.gain.DisplayedNormalization::class.java, List::class.java, Long::class.javaPrimitiveType).also { it.isAccessible = true }.invoke(s, false, null, emptyList<Any>(), 0L) // Gliding Level G3/G4: disposePassage(handOverHold, outgoingSnapshot)
    }

    /**
     * TA1 (what tested): A new session reads start = -1 and end = -1; markPassageMix(48_000, 24_000) makes start
     *   48_000 and end 72_000 (the cut and the cut plus h); a second mark (10, 5) overwrites to 10 and 15;
     *   disposePassage() (reflection, passageHost null) resets both to -1; a dispose on an already-clear session
     *   leaves both -1; a mark after a dispose arms the span again (60, 40) -> 60 and 100.
     *
     * TA2 (user-observable): The "crossfade" label the screens show during a blend spans exactly the cut to the cut
     *   plus the fade length, and a seek, skip, stop or rebuild that disposes the Passage takes the label away
     *   rather than leaving it on the screens; a later blend shows again.
     *
     * TA3 (semantics): Preserves G1b2-2 (the span the coordinator derives the label from is the session's arm and
     *   its dispose, nothing else) and G1b2-4 (two @Volatile Longs). DECLARED: disposePassage is reached by
     *   reflection, its four call sites inside the pacing loop being pinned in PassageWiringPinTest; the write
     *   ORDER (end before start) is a text pin there, a single-thread test cannot observe it.
     */
    @Test
    fun `markPassageMix arms the span and disposePassage withdraws both ends`() {
        val s = session()
        assertEquals(-1L, s.passageMixStartFrames)
        assertEquals(-1L, s.passageMixEndFrames)
        s.markPassageMix(48_000L, 24_000)
        assertEquals(48_000L, s.passageMixStartFrames)
        assertEquals(72_000L, s.passageMixEndFrames)
        s.markPassageMix(10L, 5)
        assertEquals(10L, s.passageMixStartFrames)
        assertEquals(15L, s.passageMixEndFrames)
        dispose(s)
        assertEquals(-1L, s.passageMixStartFrames)
        assertEquals(-1L, s.passageMixEndFrames)
        dispose(s)
        assertEquals(-1L, s.passageMixStartFrames)
        assertEquals(-1L, s.passageMixEndFrames)
        s.markPassageMix(60L, 40)
        assertEquals(60L, s.passageMixStartFrames)
        assertEquals(100L, s.passageMixEndFrames)
    }

    private fun disposeWith(s: PacedStreamingSession, handOver: Boolean, snap: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization?, kept: List<PassageEdge>, cut: Long) {
        PacedStreamingSession::class.java.getDeclaredMethod("disposePassage", Boolean::class.javaPrimitiveType, com.voxmachinaaudio.player.engine.gain.DisplayedNormalization::class.java, List::class.java, Long::class.javaPrimitiveType)
            .also { it.isAccessible = true }.invoke(s, handOver, snap, kept, cut)
    }

    /**
     * TA1 (what tested): The cut-window re-base on the REAL method. A real session; `disposePassage(true, snapB, [PassageEdge(950,000, snapA, moved)], 959,200)` (reflection). The published front is the KEPT
     *   entry at the re-based frame 950,000 - 959,200 = -9,200 with its snapshot and moved bit intact, ahead of the hand-over; the real queue's settle pops it ONCE (its fire sees snapA) and then the
     *   front is the hand-over (`Long.MAX_VALUE`, snapB), never crossed at any position. With handOverHold = false the kept list is discarded and the queue is empty.
     *   DECLARED LIMIT: the inert sink is not a NativeUsbByteSink, so the source depth reads 0 and the deployed position at emitted 0 is 0: the re-based edge (<= 0) reads CROSSED, so `pending` is false here
     *   (with the real guard ring it is true; that figure is the executed rows of `GlidingLevelCutWindowTest`). The settle is the queue's own call with the figures the pacing loop's `settlePassageEdges()` passes
     *   (the local function cannot be reached).
     * TA2 (user-observable): After a skip the DAC's level step at a kept edge fires once, then the hold at the skip's outgoing level waits for its placement.
     * TA3 (semantics): Cut-window cure, Logis P1 (a real-session artifact for the re-base). Fails if the entry is not re-based by the cut, is installed behind the hand-over, is lost, or pops twice.
     */
    @Test
    fun `disposePassage re-bases a kept edge ahead of the hand-over and the settle pops it once`() {
        val gc = GlidingSeam.controller(PassageEdgeQueue())
        GlidingSeam.live(gc, 6.0)
        val snapA = GlidingSeam.leadingState(gc)
        GlidingSeam.live(gc, 0.0)
        val snapB = GlidingSeam.leadingState(gc)
        val bpf = com.voxmachinaaudio.player.audio.FrameMath.bytesPerFrame(2, 3)
        val s = session()
        disposeWith(s, true, snapB, listOf(PassageEdge(950_000L, snapA, true)), 959_200L)
        val front = s.passageEdges.published.front!!
        assertEquals("re-based by the cut", -9_200L, front.edgeFrames)
        assertEquals(snapA, front.snapshot)
        assertEquals(true, front.moved)
        assertEquals("inert sink: depth 0, deployed 0 >= -9,200 (declared)", false, s.passageEdges.published.pending)
        val fired = ArrayList<PassageEdge>()
        s.passageEdges.settle(0L, 0, bpf) { fired.add(it) }
        assertEquals("popped once at its re-based edge", listOf(-9_200L), fired.map { it.edgeFrames })
        assertEquals(snapA, fired.single().snapshot)
        val hand = s.passageEdges.published.front!!
        assertEquals("then the hand-over", Long.MAX_VALUE, hand.edgeFrames)
        assertEquals(snapB, hand.snapshot)
        s.passageEdges.settle(5_000_000L, 0, bpf) { fired.add(it) }
        assertEquals("never again", 1, fired.size)

        val n = session()
        disposeWith(n, false, null, listOf(PassageEdge(950_000L, snapA, true)), 959_200L)
        assertEquals("no hand-over: the kept list is discarded", true, n.passageEdges.isEmpty())
    }
}
