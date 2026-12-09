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
import com.voxmachinaaudio.player.audio.AnsweringCondition
import com.voxmachinaaudio.player.audio.AnsweringWitness
import com.voxmachinaaudio.player.audio.AnsweringWitness.CaptureAlt
import com.voxmachinaaudio.player.audio.AnsweringCause
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.NativeUsbByteSink
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.UsbByteSink
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A scripted [UsbDeviceConnection] for [PacedStreamingSessionAnsweringClaimTest]: logs every claim and release to
 * the log it shares with the recording sink, and refuses the claim of the interface ids in [refusedClaims].
 * Control transfers answer as a UAC2 clock source that returns no readback.
 */
@Implements(UsbDeviceConnection::class)
class AnsweringClaimConnectionShadow {
    var events: MutableList<String> = CopyOnWriteArrayList()
    var refusedClaims: Set<Int> = emptySet()

    @Implementation
    fun getFileDescriptor(): Int = 42

    @Implementation
    fun claimInterface(iface: UsbInterface, force: Boolean): Boolean {
        val granted = iface.id !in refusedClaims
        events += "claim(id=${iface.id}, force=$force)=$granted"
        return granted
    }

    @Implementation
    fun releaseInterface(iface: UsbInterface): Boolean {
        events += "release(id=${iface.id})"
        return true
    }

    @Implementation
    fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeout: Int): Int =
        when (requestType) {
            0x21 -> 4   // UAC2 SET_CUR accepted
            0xA1 -> 0   // UAC2 GET_CUR: no data, so no readback
            else -> -1
        }
}

/**
 * The claims of the capture-stream pacing mode, through the REAL [PacedStreamingSession.start] on the JVM (the
 * fixture follows [PacedStreamingSessionSecondAskingTest]): a Robolectric sdk-33 runner, a [UsbDevice] built by
 * reflection with an Audio Control interface (0), the playback Audio Streaming interface (1) and a capture Audio
 * Streaming interface (2), a scripted connection, and a recording [UsbByteSink]. A session that opens is ended
 * promptly by a scripted fault right after the open, so no case reaches native code or the pacing loop.
 *
 * The target claim keeps its fail-fast; the capture claim is auxiliary: made only for a profile that carries a
 * source whose capacity rule passes at this rate, never failing the start, and released with the target.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [AnsweringClaimConnectionShadow::class])
class PacedStreamingSessionAnsweringClaimTest {

    private companion object {
        const val AC_INTERFACE = 0
        const val AS_INTERFACE = 1
        const val CAPTURE_INTERFACE = 2
        const val REQUESTED_HZ = 44_100
        const val STOP_HERE = "scripted stop after the open"
    }

    private class RecordingSink(private val events: MutableList<String>) : UsbByteSink {
        var openCount = 0
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {
            openCount++
            events += "sink.open"
        }
        override fun notifySetCurResult(succeeded: Boolean) { throw IllegalStateException(STOP_HERE) }
        override fun write(buffer: PackedAudioBuffer) {}
        override fun close() { events += "sink.close" }
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()
    }

    private class FakeFloatSource : PcmFloatSource {
        override val sampleRateHz = REQUESTED_HZ
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    private class Run(val session: PacedStreamingSession, val sink: RecordingSink, val events: List<String>)

    private fun usbInterface(id: Int, subclass: Int): UsbInterface = ReflectionHelpers.callConstructor(
        UsbInterface::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, id),
        ClassParameter.from(Int::class.javaPrimitiveType, 1),
        ClassParameter.from(String::class.java, "IF$id"),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
        ClassParameter.from(Int::class.javaPrimitiveType, subclass),
        ClassParameter.from(Int::class.javaPrimitiveType, 0),
    )

    private fun source(maxPacketBytes: Int) = AnsweringWitness.Source(
        captureInterface = CAPTURE_INTERFACE,
        inEndpointAddress = 0x81,
        bInterval = 1,
        alts = listOf(CaptureAlt(alt = 1, maxPacketBytes = maxPacketBytes, bytesPerFrame = 8)),
    )

    /** Starts a session whose profile carries [answering]; [refused] are the interface ids whose claim the connection refuses. */
    private fun start(
        answering: AnsweringWitness?,
        refused: Set<Int> = emptySet(),
        nativeSink: NativeUsbByteSink? = null,
    ): Run {
        val device = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(
            device, "mInterfaces",
            arrayOf(usbInterface(AC_INTERFACE, 0x01), usbInterface(AS_INTERFACE, 0x02), usbInterface(CAPTURE_INTERFACE, 0x02)),
        )
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val events: MutableList<String> = CopyOnWriteArrayList()
        val shadow = Shadow.extract<AnsweringClaimConnectionShadow>(connection)
        shadow.events = events
        shadow.refusedClaims = refused
        val sink = RecordingSink(events)
        val profile = DescriptorProfile(
            interfaceNumber = AS_INTERFACE,
            alternateSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = -1,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 400,
            sampleRates = setOf(REQUESTED_HZ),
            clockSourceId = 1,
            acInterfaceNumber = AC_INTERFACE,
            answering = answering,
        )
        val spec = StreamSpec(
            sampleRateHz = REQUESTED_HZ,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            payloadFormat = PayloadFormat.S24_IN_32,
            endpointAddress = 0x01,
            feedbackEndpointAddress = -1,
            syncType = SyncType.ASYNCHRONOUS,
            maxPacketSize = 400,
        )
        val session = PacedStreamingSession(
            device = device,
            connection = connection,
            profile = profile,
            spec = spec,
            source = FakeFloatSource(),
            sink = nativeSink ?: sink,
            targetFrames = 200_000L,
            wakeLock = null,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            postSetCurDelayOverrideMs = 0L,
        )
        // A real sink has no native library here: its open fails once the session has handed it what it was told.
        if (nativeSink != null) runCatching { session.start() } else session.start()
        return Run(session, sink, events)
    }

    // The Audio Control interface is claimed and released around each clock request (the funnel), apart from the
    // streaming claims under test; only the Audio Streaming interfaces are read here.
    private fun Run.claims(): List<String> = events.filter { it.startsWith("claim(") && !it.startsWith("claim(id=$AC_INTERFACE,") }
    private fun Run.releases(): List<String> = events.filter { it.startsWith("release(") && it != "release(id=$AC_INTERFACE)" }

    // TA1 (what tested): a profile with a source whose packet holds the window (7 frames of 8 bytes at 44.1 kHz
    //   and 8000 packets a second) claims the target interface and then the capture interface, both forced, before
    //   the sink opens; the Audio Control interface is never claimed; both are released after the sink closes.
    // TA2 (user-observable): the device's input is held only while the mode can be used.
    // TA3: claim (the target and the capture claim at the same loop call site; the AC interface stays unclaimed).
    @Test
    fun `a source that fits claims the capture interface beside the target and releases both`() {
        val run = start(source(maxPacketBytes = 400))
        assertEquals(listOf("claim(id=1, force=true)=true", "claim(id=2, force=true)=true"), run.claims())
        assertTrue(run.events.indexOf("claim(id=2, force=true)=true") < run.events.indexOf("sink.open"))
        assertEquals(1, run.sink.openCount)
        assertTrue(run.session.lastError().orEmpty(), run.session.lastError().orEmpty().contains(STOP_HERE))
        assertEquals(setOf("release(id=1)", "release(id=2)"), run.releases().toSet())
        assertEquals(2, run.releases().size)
        assertTrue("released after the sink closed", run.events.indexOf("sink.close") < run.events.indexOf("release(id=1)"))
        assertTrue(
            "the Audio Control interface is claimed only around clock requests, never held for the stream",
            run.events.indexOf("sink.open") > run.events.lastIndexOf("claim(id=$AC_INTERFACE, force=true)=true") &&
                run.events.lastIndexOf("release(id=$AC_INTERFACE)") < run.events.indexOf("sink.open"),
        )
    }

    // TA1 (what tested): a source whose packet cannot hold the window (40 bytes < 56), an unmet condition, and no
    //   witness at all claim the target interface only; the open and the scripted fault happen as before.
    // TA2 (user-observable): a device the mode cannot serve at this rate keeps its input free.
    @Test
    fun `no capture claim without a source or when the capacity rule fails`() {
        for ((label, witness) in listOf(
            "capacity fails" to source(maxPacketBytes = 40),
            "unmet condition" to AnsweringWitness.Unmet(AnsweringCondition.PARTNER),
            "no witness" to null,
        )) {
            val run = start(witness)
            assertEquals(label, listOf("claim(id=1, force=true)=true"), run.claims())
            assertEquals(label, 1, run.sink.openCount)
            assertEquals(label, listOf("release(id=1)"), run.releases())
        }
    }

    // TA1 (what tested): the host refuses the capture claim: the target is still claimed, the sink still opens
    //   (the session ends at the scripted fault, not at a claim failure), and only the target is released.
    // TA2 (user-observable): a refused input means today's sizing; playback starts all the same.
    // TA3: no failure of the mode refuses playback.
    @Test
    fun `a refused capture claim never fails the start`() {
        val run = start(source(maxPacketBytes = 400), refused = setOf(CAPTURE_INTERFACE))
        assertEquals(listOf("claim(id=1, force=true)=true", "claim(id=2, force=true)=false"), run.claims())
        assertEquals(1, run.sink.openCount)
        assertTrue(run.session.lastError().orEmpty(), run.session.lastError().orEmpty().contains(STOP_HERE))
        assertEquals(listOf("release(id=1)"), run.releases())
        assertFalse(run.session.lastError().orEmpty().contains("claim interface failed"))
    }

    // TA1 (what tested): the host refuses the TARGET claim: the start fails fast with the claim error, the sink never
    //   opens, and whatever was claimed is released (a capture interface claimed before the refusal is not leaked).
    // TA2 (user-observable): a device that cannot be claimed reports a clear error, not a hang.
    @Test
    fun `a refused target claim still fails the start and leaks no claim`() {
        val run = start(source(maxPacketBytes = 400), refused = setOf(AS_INTERFACE))
        assertEquals(0, run.sink.openCount)
        assertEquals(SessionState.ERROR, run.session.state.value)
        assertTrue(run.session.lastError().orEmpty(), run.session.lastError().orEmpty().contains("USB claim interface failed"))
        val claimedIds = run.claims().filter { it.endsWith("=true") }.map { it.substringAfter("id=").substringBefore(",") }.toSet()
        val releasedIds = run.releases().map { it.substringAfter("id=").substringBefore(")") }.toSet()
        assertEquals("every claimed interface is released", claimedIds, releasedIds)
    }

    // TA1 (what tested): what the session hands the real sink before the open: a source that fits and a granted
    //   claim give the capture alt (alt 1) and no session cause; a source whose packet cannot hold the window gives
    //   no alt and CAPACITY_MISS; a refused capture claim gives no alt and CLAIM_REFUSED; an unmet condition and no
    //   witness give no alt and no cause. The sink's diagnostics, before native reports anything, carry the cause
    //   and never read as capture-sourced.
    // TA2 (user-observable): the diagnostics say why a device with a capture stream is not followed.
    @Test
    fun `the session hands the sink the capture alt or the reason it has none`() {
        data class Case(val label: String, val witness: AnsweringWitness?, val refused: Set<Int>, val alt: Int?, val cause: AnsweringCause)
        for (c in listOf(
            Case("fits and claimed", source(400), emptySet(), 1, AnsweringCause.OFF),
            Case("capacity miss", source(40), emptySet(), null, AnsweringCause.CAPACITY_MISS),
            Case("claim refused", source(400), setOf(CAPTURE_INTERFACE), null, AnsweringCause.CLAIM_REFUSED),
            Case("unmet condition", AnsweringWitness.Unmet(AnsweringCondition.PARTNER), emptySet(), null, AnsweringCause.OFF),
            Case("no witness", null, emptySet(), null, AnsweringCause.OFF),
        )) {
            val sink = NativeUsbByteSink()
            start(c.witness, c.refused, sink)
            assertEquals(c.label, c.alt, sink.answeringCaptureAlt?.alt)
            assertEquals(c.label, c.cause, sink.answeringSessionCause)
            val diag = sink.diagnostics()
            assertEquals(c.label, c.cause, diag.answeringCause)
            assertFalse(c.label, diag.feedbackSourceCapture)
        }
    }
}
