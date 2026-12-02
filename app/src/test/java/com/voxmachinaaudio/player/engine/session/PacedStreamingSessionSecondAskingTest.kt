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
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A scripted [UsbDeviceConnection] for [PacedStreamingSessionSecondAskingTest]: answers both the UAC2 clock-source requests
 * (SET_CUR 0x21, GET_CUR 0xA1) and the UAC1 endpoint requests (SET_CUR 0x22 / GET_CUR 0xA2), counts each, and logs every call
 * to the log it shares with the recording sink so cross-object order can be asserted. The UAC2 GET_CUR readback answers are a
 * per-call script (null = the transfer returned no data), which is how a test varies the clock readback per walk.
 */
@Implements(UsbDeviceConnection::class)
class SecondAskingConnectionShadow {
    var events: MutableList<String> = CopyOnWriteArrayList()
    var uac2SetCurRc: Int = 4
    var uac2ReadbackAnswers: List<Int?> = listOf(null)
    var uac1SetCurRc: Int = -1
    val uac2SetCurCount = java.util.concurrent.atomic.AtomicInteger()
    val uac2GetCurCount = java.util.concurrent.atomic.AtomicInteger()
    val uac1TransferCount = java.util.concurrent.atomic.AtomicInteger()

    @Implementation
    fun getFileDescriptor(): Int = 42

    @Implementation
    fun claimInterface(iface: UsbInterface, force: Boolean): Boolean {
        events += "connection.claimInterface(id=${iface.id})"
        return true
    }

    @Implementation
    fun releaseInterface(iface: UsbInterface): Boolean {
        events += "connection.releaseInterface(id=${iface.id})"
        return true
    }

    @Implementation
    fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeout: Int): Int {
        return when (requestType) {
            0x21 -> {
                uac2SetCurCount.incrementAndGet()
                events += "connection.controlTransfer(UAC2_SET_CUR)"
                uac2SetCurRc
            }
            0xA1 -> {
                val step = uac2GetCurCount.getAndIncrement()
                events += "connection.controlTransfer(UAC2_GET_CUR)"
                val answer = uac2ReadbackAnswers.getOrElse(step) { uac2ReadbackAnswers.last() }
                if (answer == null || buffer == null) {
                    0
                } else {
                    for (i in 0 until 4) buffer[i] = ((answer shr (8 * i)) and 0xFF).toByte()
                    4
                }
            }
            0x22 -> {
                uac1TransferCount.incrementAndGet()
                events += "connection.controlTransfer(UAC1_SET_CUR)"
                uac1SetCurRc
            }
            0xA2 -> {
                uac1TransferCount.incrementAndGet()
                events += "connection.controlTransfer(UAC1_GET_CUR)"
                0
            }
            else -> {
                events += "connection.controlTransfer(other=0x${requestType.toString(16)})"
                -1
            }
        }
    }
}

/**
 * Rite of the Second Asking, Tier B, through the REAL [PacedStreamingSession.start] on the JVM (campaign section 5, "JVM, Tier B with a fake sink,
 * fake configurator and injected clock"). The fixture follows [PacedStreamingSessionRefusedChainTest]: a Robolectric sdk-33 runner, a [UsbDevice] built
 * by reflection, a scripted connection, a recording [UsbByteSink]. The real [Uac2StreamConfigurator.configurePreOpen] and the real Uac1 configurator run
 * over the scripted connection; the configurator is counted by its observable transfers (one UAC2 SET_CUR and one GET_CUR per walk). The re-walk waits are
 * the real 100 ms and 300 ms sleeps (the brief forbids a production seam); no test here runs longer than about two seconds.
 *
 * A refused open is the sink throwing the native text "Native transport open failed: setinterface_failed_errno=N_attempts=M", exactly what
 * `NativeUsbByteSink.open` throws. A session that opens is ended promptly by a scripted fault AFTER the write-once block (a throwing
 * `sink.notifySetCurResult` on UAC2; the in-band UAC1 SET_CUR refusal on UAC1), so no case reaches native code or the pacing loop.
 *
 * Declared unreachable without a production seam: `feedbackDiscoveryPermitted` on the second walk. It is written only onto a `NativeUsbByteSink`
 * (final, JNI-backed), which a JVM test cannot construct and open. The last-walk-wins property is proven here through the write-once block
 * (`clockReadbackRateHz` / `clockReadbackMatch` in the error snapshot), which reads the same `uac2Outcome` the config reads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [SecondAskingConnectionShadow::class])
class PacedStreamingSessionSecondAskingTest {

    private companion object {
        const val AS_INTERFACE = 1
        const val AC_INTERFACE = 0
        const val REQUESTED_HZ = 44_100
        const val TRANSIENT = "Native transport open failed: setinterface_failed_errno=71_attempts=5"
        const val STOP_HERE = "scripted stop after the write-once block"
    }

    /** Records every sink call into the shared log; [openScript] gives each open call a throw (or null = success). */
    private class RecordingSink(
        private val events: MutableList<String>,
        private val openScript: List<Throwable?>,
        private val throwAfterOpen: Boolean,
    ) : UsbByteSink {
        var openCount = 0
        var closeCount = 0
        var onOpen: (Int) -> Unit = {}
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {
            val index = openCount++
            events += "sink.open#${index + 1}"
            onOpen(index)
            openScript.getOrNull(index)?.let { throw it }
        }
        override fun notifySetCurResult(succeeded: Boolean) {
            events += "sink.notifySetCurResult"
            if (throwAfterOpen) throw IllegalStateException(STOP_HERE)
        }
        override fun write(buffer: PackedAudioBuffer) { events += "sink.write" }
        override fun close() { closeCount++; events += "sink.close" }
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

    private class Rig(
        val session: PacedStreamingSession,
        val sink: RecordingSink,
        val shadow: SecondAskingConnectionShadow,
        val events: List<String>,
    )

    private fun profile(uac1: Boolean) = DescriptorProfile(
        interfaceNumber = AS_INTERFACE,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 294,
        sampleRates = setOf(REQUESTED_HZ),
        isUac1 = uac1,
        endpointSamplingFreqControl = uac1,
        clockSourceId = if (uac1) -1 else 1,
        acInterfaceNumber = if (uac1) -1 else AC_INTERFACE,
    )

    private fun spec() = StreamSpec(
        sampleRateHz = REQUESTED_HZ,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 294,
    )

    private fun usbInterface(id: Int, subclass: Int): UsbInterface = ReflectionHelpers.callConstructor(
        UsbInterface::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, id),
        ClassParameter.from(Int::class.javaPrimitiveType, 1),
        ClassParameter.from(String::class.java, "IF$id"),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
        ClassParameter.from(Int::class.javaPrimitiveType, subclass),
        ClassParameter.from(Int::class.javaPrimitiveType, 0),
    )

    private fun rig(
        uac1: Boolean,
        openScript: List<Throwable?>,
        retryOverride: Int? = null,
        readback: List<Int?> = listOf(null),
    ): Rig {
        val device = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(
            device, "mInterfaces",
            arrayOf(usbInterface(AC_INTERFACE, 0x01), usbInterface(AS_INTERFACE, 0x02)),
        )
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val events: MutableList<String> = CopyOnWriteArrayList()
        val shadow = Shadow.extract<SecondAskingConnectionShadow>(connection)
        shadow.events = events
        shadow.uac2ReadbackAnswers = readback
        val sink = RecordingSink(events, openScript, throwAfterOpen = !uac1)
        val session = PacedStreamingSession(
            device = device,
            connection = connection,
            profile = profile(uac1),
            spec = spec(),
            source = FakeFloatSource(),
            sink = sink,
            targetFrames = 200_000L,
            wakeLock = null,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            postSetCurDelayOverrideMs = 0L,
            setInterfaceRetryCountOverride = retryOverride,
        )
        return Rig(session, sink, shadow, events)
    }

    private fun refusal(text: String) = IllegalStateException(text)

    // TA1: runs the real PacedStreamingSession.start() on a UAC2 profile whose sink opens at once: asserts exactly one sink.open and exactly one UAC2 SET_CUR and one UAC2 GET_CUR
    //      (the single configurePreOpen), the events in today's order (claim, SET_CUR, GET_CUR, open), and the session ends only at the scripted fault after the write-once block (ERROR,
    //      lastError carries the scripted text, not a refusal), with the sink closed once because it opened.
    // TA2: a DAC that accepts the interface the first time starts exactly as before this rite: no extra clock request, no second open, no added wait.
    // TA3: Rite of the Second Asking I1 (a first-try success issues exactly today's transfers in today's order); section 5 "first-try success makes exactly one configurePreOpen and one open".
    @Test
    fun `first-try success makes one pre-open walk and one open`() {
        val rig = rig(uac1 = false, openScript = emptyList())
        rig.session.start()

        assertEquals(1, rig.sink.openCount)
        assertEquals(1, rig.shadow.uac2SetCurCount.get())
        assertEquals(1, rig.shadow.uac2GetCurCount.get())
        val walkEvents = rig.events.filter { it.startsWith("connection.controlTransfer") || it.startsWith("sink.open") }
        assertEquals(
            listOf("connection.controlTransfer(UAC2_SET_CUR)", "connection.controlTransfer(UAC2_GET_CUR)", "sink.open#1"),
            walkEvents,
        )
        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertTrue(rig.session.lastError().orEmpty(), rig.session.lastError().orEmpty().contains(STOP_HERE))
        assertEquals("the sink opened, so it is closed exactly once", 1, rig.sink.closeCount)
    }

    // TA1: the sink throws the native refusal text once (errno 71) then opens, on a UAC2 profile with the default Communion Attempts (null override): asserts 2 sink.open calls, and the
    //      configurePreOpen walk repeated: 2 UAC2 SET_CUR and 2 GET_CUR, in the order SET_CUR, GET_CUR, open#1, SET_CUR, GET_CUR, open#2 with no claim of the audio interface between them
    //      (the claim is held), and the session ends at the scripted fault, not at the refusal.
    // TA2: a DAC that refuses the interface select once and accepts it on the second asking plays the track, with no replug and no error bubble.
    // TA3: Rite of the Second Asking section 2 Tier B (re-walk today's sequence in today's order; the claim is not repeated), section 5 "transient refusal then success".
    @Test
    fun `a transient refusal then success walks the open sequence twice`() {
        val rig = rig(uac1 = false, openScript = listOf(refusal(TRANSIENT), null))
        rig.session.start()

        assertEquals(2, rig.sink.openCount)
        assertEquals(2, rig.shadow.uac2SetCurCount.get())
        assertEquals(2, rig.shadow.uac2GetCurCount.get())
        val walkEvents = rig.events.filter { it.startsWith("connection.controlTransfer") || it.startsWith("sink.open") }
        assertEquals(
            listOf(
                "connection.controlTransfer(UAC2_SET_CUR)", "connection.controlTransfer(UAC2_GET_CUR)", "sink.open#1",
                "connection.controlTransfer(UAC2_SET_CUR)", "connection.controlTransfer(UAC2_GET_CUR)", "sink.open#2",
            ),
            walkEvents,
        )
        val audioClaims = rig.events.count { it == "connection.claimInterface(id=$AS_INTERFACE)" }
        assertEquals("the audio streaming claim is made once and held across the re-walk", 1, audioClaims)
        assertTrue(rig.session.lastError().orEmpty(), rig.session.lastError().orEmpty().contains(STOP_HERE))
        assertEquals(1, rig.sink.closeCount)
    }

    // TA1: the clock readback differs per walk: walk 1 reads back nothing (null), walk 2 reads back 44 100 Hz; after a refused first open and a successful second, the error snapshot's
    //      write-once block carries clockReadbackRateHz 44 100 and clockReadbackMatch true (the LAST walk's readback). The mirror: walk 1 reads back 44 100, walk 2 reads back nothing;
    //      the snapshot carries clockReadbackRateHz null and clockReadbackMatch null (the last walk's absence, not the first walk's value).
    // TA2: the clock rate the diagnostics report for a track is the one the stream actually runs at, the readback of the walk that opened, not of a walk that was refused.
    // TA3: Rite of the Second Asking section 2 ("The last successful walk's outcome wins: uac2Outcome, the sink config and the write-once diagnostic block all come from it");
    //      Rite of the Reported Rate (rate truth is the readback the stream runs at).
    @Test
    fun `the write-once block carries the last walks clock readback`() {
        val laterReads = rig(uac1 = false, openScript = listOf(refusal(TRANSIENT), null), readback = listOf(null, REQUESTED_HZ))
        laterReads.session.start()
        val a = checkNotNull(laterReads.session.snapshots.value).session
        assertEquals(REQUESTED_HZ, a.clockReadbackRateHz)
        assertEquals(true, a.clockReadbackMatch)

        val earlierReads = rig(uac1 = false, openScript = listOf(refusal(TRANSIENT), null), readback = listOf(REQUESTED_HZ, null))
        earlierReads.session.start()
        val b = checkNotNull(earlierReads.session.snapshots.value).session
        assertNull("the refused first walk's readback is not the session's", b.clockReadbackRateHz)
        assertNull(b.clockReadbackMatch)
        assertEquals(2, earlierReads.shadow.uac2GetCurCount.get())
    }

    // TA1: a UAC1 profile whose sink throws the transient refusal once then opens: asserts 2 sink.open calls, NO UAC2 transfer at all (no pre-open SET_CUR or GET_CUR, before or between the
    //      opens), the first UAC1 transfer (the post-open endpoint SET_CUR) comes after open#2, and no controlTransfer lies between open#1 and open#2.
    // TA2: a UAC1 DAC that refuses the interface select once and then accepts it is asked again with the same quiet sequence as before: nothing is sent to it between the two askings.
    // TA3: Rite of the Second Asking section 2 Tier B ("UAC1 `sink.open` only"), section 5 "UAC1 re-walk is open only"; Ancient Voice Coda G2 (UAC1 SET_CUR follows sink.open).
    @Test
    fun `a UAC1 re-walk is the open only`() {
        val rig = rig(uac1 = true, openScript = listOf(refusal(TRANSIENT), null))
        rig.session.start()

        assertEquals(2, rig.sink.openCount)
        assertEquals(0, rig.shadow.uac2SetCurCount.get())
        assertEquals(0, rig.shadow.uac2GetCurCount.get())
        val firstOpen = rig.events.indexOf("sink.open#1")
        val secondOpen = rig.events.indexOf("sink.open#2")
        assertTrue(firstOpen >= 0 && secondOpen > firstOpen)
        assertTrue(
            "nothing but the open is sent between the askings: ${rig.events.subList(firstOpen, secondOpen + 1)}",
            rig.events.subList(firstOpen + 1, secondOpen).none { it.startsWith("connection.controlTransfer") || it.startsWith("sink.") },
        )
        val firstUac1 = rig.events.indexOfFirst { it.startsWith("connection.controlTransfer(UAC1") }
        assertTrue("the UAC1 SET_CUR follows the second open", firstUac1 > secondOpen)
        assertEquals(SessionState.ERROR, rig.session.state.value)
    }

    // TA1: through the real start() on UAC2, the sink throws an ENOSPC refusal ("errno=28_attempts=5") once then opens: asserts 2 sink.open and 2 UAC2 SET_CUR (the walk repeated), the session ends at the scripted
    //      fault (lastError carries the scripted text, not the refusal), and the sink is closed once. The same for ENOMEM (12).
    // TA2: a DAC that refused for bandwidth is asked again and plays the track, with no replug and no error bubble.
    // TA3: Rite of the Second Asking Amendment A1 (ENOSPC and ENOMEM are transient and so re-walked by Tier B); section 12 Proof ("an ENOSPC refusal, then success").
    @Test
    fun `an ENOSPC refusal then success walks the open sequence twice`() {
        for (errno in listOf(28, 12)) {
            val text = "Native transport open failed: setinterface_failed_errno=${errno}_attempts=5"
            val rig = rig(uac1 = false, openScript = listOf(refusal(text), null))
            rig.session.start()
            assertEquals("errno $errno", 2, rig.sink.openCount)
            assertEquals("errno $errno", 2, rig.shadow.uac2SetCurCount.get())
            assertTrue("errno $errno: ${rig.session.lastError()}", rig.session.lastError().orEmpty().contains(STOP_HERE))
            assertEquals("errno $errno", 1, rig.sink.closeCount)
        }
    }

    // TA1: Communion Attempts override 1 and a transient refusal: asserts exactly 1 sink.open, the session ends ERROR with lastError carrying the native refusal text, the sink (never opened) is not
    //      closed, and the audio interface is released. The control with override 2 re-walks (2 opens), so the override is what stopped it.
    // TA2: with Communion Attempts at 1 the Engine behaves exactly as before this rite: one asking, then the error, no wait.
    // TA3: Rite of the Second Asking I3 (Communion Attempts = 1 reproduces today's behaviour exactly); section 2 "Slider = 1 disables Tier B (read from the effective count)".
    @Test
    fun `communion attempts one ends in ERROR after one open`() {
        val rig = rig(uac1 = true, openScript = listOf(refusal(TRANSIENT), null), retryOverride = 1)
        rig.session.start()

        assertEquals(1, rig.sink.openCount)
        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertEquals(SessionOutcome.ERROR, rig.session.terminalOutcome())
        assertTrue(rig.session.lastError().orEmpty(), rig.session.lastError().orEmpty().contains("setinterface_failed_errno=71"))
        assertEquals(0, rig.sink.closeCount)
        assertTrue(rig.events.contains("connection.releaseInterface(id=$AS_INTERFACE)"))

        val control = rig(uac1 = true, openScript = listOf(refusal(TRANSIENT), null), retryOverride = 2)
        control.session.start()
        assertEquals(2, control.sink.openCount)
    }

    // TA1: a device-gone refusal (errno 19) on UAC2 with the default cap: asserts exactly 1 sink.open, exactly 1 UAC2 SET_CUR (no re-walk), the session ends ERROR with lastError carrying
    //      "setinterface_failed_errno=19", and the sink is not closed. Repeats for errno 2 and 108.
    // TA2: a DAC that was unplugged fails at once; the listener is not made to wait behind re-asking a device that is not there.
    // TA3: Rite of the Second Asking I2 (no retry or re-walk follows a device-gone errno); section 5 "device-gone errno, no re-walk".
    @Test
    fun `a device-gone refusal is one open then ERROR`() {
        for (errno in listOf(19, 2, 108)) {
            val text = "Native transport open failed: setinterface_failed_errno=${errno}_attempts=1"
            val rig = rig(uac1 = false, openScript = listOf(refusal(text), null))
            rig.session.start()
            assertEquals("errno $errno", 1, rig.sink.openCount)
            assertEquals("errno $errno", 1, rig.shadow.uac2SetCurCount.get())
            assertEquals("errno $errno", SessionState.ERROR, rig.session.state.value)
            assertTrue("errno $errno", rig.session.lastError().orEmpty().contains("setinterface_failed_errno=$errno"))
            assertEquals("errno $errno", 0, rig.sink.closeCount)
        }
    }

    // TA1: the sink refuses transiently on all three asks (the original plus two re-walks) on UAC2: asserts exactly 3 sink.open and 3 UAC2 SET_CUR, ERROR, lastError carrying the refusal text,
    //      sink not closed. The bound is the count; a fourth ask is never made.
    // TA2: a DAC that refuses every asking is failed after a bounded time (about 400 ms of waits) and the error shows; the next Play retries as today.
    // TA3: Rite of the Second Asking section 2 Tier B ("at most 2 re-walks"; "the count is the bound"); section 7 TRIPWIRE.
    @Test
    fun `three transient refusals end in ERROR after three walks`() {
        val rig = rig(uac1 = false, openScript = listOf(refusal(TRANSIENT), refusal(TRANSIENT), refusal(TRANSIENT), null))
        rig.session.start()

        assertEquals(3, rig.sink.openCount)
        assertEquals(3, rig.shadow.uac2SetCurCount.get())
        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertTrue(rig.session.lastError().orEmpty().contains("setinterface_failed_errno=71"))
        assertEquals(0, rig.sink.closeCount)
    }

    // TA1: stop() is called from a second thread while the first re-walk wait (100 ms) is running (it fires 30 ms after the first refused open): asserts the session ends CANCELLED with terminalOutcome
    //      CANCELLED (not ERROR, lastError null), exactly 1 sink.open, exactly 1 UAC2 SET_CUR (no transfer of a second walk), sink.close never called, and the audio streaming interface released.
    // TA2: a track skipped or stopped while its DAC is being re-asked ends quietly: no error bubble, no further USB traffic, and the DAC interface is handed back.
    // TA3: Rite of the Second Asking I4 (a stop ends the tier before its next transfer; the session ends CANCELLED, never ERROR); section 5 "stop during a wait, no further call and CANCELLED".
    @Test
    fun `a stop during the rewalk wait ends CANCELLED with no second walk and the interface released`() {
        val rig = rig(uac1 = false, openScript = listOf(refusal(TRANSIENT), null))
        val firstOpenSeen = CountDownLatch(1)
        rig.sink.onOpen = { index -> if (index == 0) firstOpenSeen.countDown() }
        val stopper = Thread {
            if (firstOpenSeen.await(10, TimeUnit.SECONDS)) {
                Thread.sleep(30)
                rig.session.stop()
            }
        }
        stopper.start()
        rig.session.start()
        stopper.join(5_000)

        assertEquals(SessionState.CANCELLED, rig.session.state.value)
        assertEquals(SessionOutcome.CANCELLED, rig.session.terminalOutcome())
        assertNull(rig.session.lastError())
        assertEquals("no second walk after the stop", 1, rig.sink.openCount)
        assertEquals("no second pre-open transfer", 1, rig.shadow.uac2SetCurCount.get())
        assertEquals(0, rig.sink.closeCount)
        assertFalse(rig.events.contains("sink.close"))
        assertTrue(
            "the audio streaming interface is released: ${rig.events}",
            rig.events.contains("connection.releaseInterface(id=$AS_INTERFACE)"),
        )
    }

    // TA1: through the real start() on UAC2, the sink throws a TRANSIENT-errno refusal that carries the timeout suffix ("errno=32_attempts=5_timeout=1") and would open on a second ask: asserts exactly 1 sink.open,
    //      exactly 1 UAC2 SET_CUR (no re-walk), ERROR with lastError carrying "_timeout=1", and the sink not closed.
    // TA2: a DAC whose interface select already timed out is failed promptly with the error; it is not asked again behind a slow endpoint.
    // TA3: Rite of the Second Asking section 2 (Tier B never re-walks after a walk that ended in ETIMEDOUT) as cured at G1; I5'.
    @Test
    fun `a refusal that saw a timeout is one open then ERROR`() {
        val text = "Native transport open failed: setinterface_failed_errno=32_attempts=5_timeout=1"
        val rig = rig(uac1 = false, openScript = listOf(refusal(text), null))
        rig.session.start()

        assertEquals(1, rig.sink.openCount)
        assertEquals(1, rig.shadow.uac2SetCurCount.get())
        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertTrue(rig.session.lastError().orEmpty(), rig.session.lastError().orEmpty().contains("_timeout=1"))
        assertEquals(0, rig.sink.closeCount)
    }
}
