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
import com.voxmachinaaudio.player.audio.Uac1EndpointSetCurHelper
import com.voxmachinaaudio.player.audio.UsbByteSink
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.SetCurRefusalCopy
import org.junit.Assert.assertEquals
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

/** One `controlTransfer` call as the session made it: all seven arguments, the buffer as passed in. */
data class ControlTransferCall(
    val requestType: Int,
    val request: Int,
    val value: Int,
    val index: Int,
    val buffer: List<Byte>?,
    val length: Int,
    val timeout: Int,
)

/**
 * A scripted [UsbDeviceConnection] for [PacedStreamingSessionRefusedChainTest] (replaces
 * Robolectric's own shadow of the class for that test only). It owns exactly the four calls the
 * session makes of a connection on the refused path — `getFileDescriptor`, `claimInterface`,
 * `releaseInterface` and the seven-argument `controlTransfer` — answers `controlTransfer` from a
 * script (the SET_CUR result code, then the GET_CUR rates), records all seven arguments of every
 * `controlTransfer` in [calls], and appends every call to [events], the log it shares with the
 * recording sink so cross-object ordering can be asserted.
 *
 * The no-response script honours the `timeout` argument it is given: it blocks for that many
 * milliseconds of real time and then returns -1, which is what usbfs yields on -ETIMEDOUT after
 * the full interval (`drivers/usb/core/devio.c` :1154-1163, returned at :1263, v7.3-rc7) and what
 * Android hands the app unchanged (AOSP `libusbhost/usbhost.c` :662;
 * `frameworks/base/core/jni/android_hardware_UsbDeviceConnection.cpp` :179-186, `main`).
 *
 * Precedent for a custom `@Implements` shadow selected through `@Config(shadows = ...)`:
 * `EnrichmentReviewViewModelAcceptTest`.
 */
@Implements(UsbDeviceConnection::class)
class ScriptedUsbDeviceConnectionShadow {

    /** The shared ordered event log (replaced by the test with the sink's). */
    var events: MutableList<String> = CopyOnWriteArrayList()

    /** Every `controlTransfer` call, all seven arguments, in order. */
    val calls: MutableList<ControlTransferCall> = CopyOnWriteArrayList()

    /** The result of `claimInterface`. */
    var claimResult: Boolean = true

    /** The result of the SET_CUR transfer: 3 = all three bytes moved; anything else = failed. */
    var setCurResult: Int = 3

    /**
     * The device never answers the SET_CUR: the transfer blocks for the `timeout` argument it is
     * given (real time) and returns -1, ignoring [setCurResult].
     */
    var setCurTimesOut: Boolean = false

    /** The SET_CUR transfer throws a [RuntimeException] (after being logged and recorded). */
    var setCurThrows: Boolean = false

    /** GET_CUR answers in order, the last repeating; `null` = the transfer returned no data. */
    var getCurAnswers: List<Int?> = listOf(null)

    private var getCurStep = 0

    @Implementation
    fun getFileDescriptor(): Int = FILE_DESCRIPTOR

    @Implementation
    fun claimInterface(iface: UsbInterface, force: Boolean): Boolean {
        events += "connection.claimInterface(id=${iface.id})"
        return claimResult
    }

    @Implementation
    fun releaseInterface(iface: UsbInterface): Boolean {
        events += "connection.releaseInterface(id=${iface.id})"
        return true
    }

    @Implementation
    fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeout: Int,
    ): Int {
        calls += ControlTransferCall(requestType, request, value, index, buffer?.toList(), length, timeout)
        return when (requestType) {
            Uac1EndpointSetCurHelper.SET_CUR_REQUEST_TYPE -> {
                events += "connection.controlTransfer(SET_CUR)"
                if (setCurThrows) throw RuntimeException(SCRIPTED_THROW_MESSAGE)
                if (setCurTimesOut) {
                    blockFor(timeout.toLong())
                    -1
                } else {
                    setCurResult
                }
            }
            Uac1EndpointSetCurHelper.GET_CUR_REQUEST_TYPE -> {
                events += "connection.controlTransfer(GET_CUR)"
                val answer = getCurAnswers.getOrElse(getCurStep) { getCurAnswers.last() }
                getCurStep++
                if (answer == null || buffer == null) {
                    0
                } else {
                    Uac1EndpointSetCurHelper.encodeSamplingFrequency(answer).copyInto(buffer)
                    3
                }
            }
            else -> error("unexpected control transfer, requestType=$requestType")
        }
    }

    /** Blocks for at least [ms] of monotonic time (a sleep that returns early is slept out). */
    private fun blockFor(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000L
        while (true) {
            val remainingNs = end - System.nanoTime()
            if (remainingNs <= 0L) break
            Thread.sleep(remainingNs / 1_000_000L, (remainingNs % 1_000_000L).toInt())
        }
    }

    companion object {
        const val FILE_DESCRIPTOR = 42
        const val SCRIPTED_THROW_MESSAGE = "scripted controlTransfer failure"
    }
}

/**
 * Rite of the Reported Rate (G1) — chain-level proof of the refused path through the REAL
 * [PacedStreamingSession.start], on the JVM: claim the audio streaming interface, open the sink,
 * mark the sink opened, run the UAC1 configurator over the connection's real `controlTransfer`,
 * write the witness fields once, throw the refusal, catch it, publish the error snapshot,
 * terminate in ERROR, and in the `finally` close the sink and THEN release the interface.
 *
 * Until this class existed that leg was crossed only by source-text pins
 * (`ReportedRateSourceGrepTest`) and by mirror tests. The seams are test-only: a Robolectric
 * sdk-33 runner; a [UsbDevice] built by reflection to carry one audio streaming interface (the
 * public no-argument constructor Robolectric adds, then the private `mInterfaces` field —
 * `claimAudioInterfaces` reads `interfaceCount` / `getInterface(i)`); a scripted connection
 * ([ScriptedUsbDeviceConnectionShadow]); a recording [UsbByteSink]. Nothing in `main` was
 * changed to make the session constructible.
 *
 * Not driven here, by design: the VERIFIED continuation (it enters the silent pre-roll and the
 * pacing loop, which reach native code) and the D0-clear case (no SET_CUR, so no refusal).
 *
 * The cases, in source order: (i) a prompt SET_CUR failure, (ii) a stuck 48 000 Hz report,
 * (iii) a SET_CUR that blocks to its timeout, (iv-a) no audio streaming interface, (iv-b) a
 * claim the connection refuses, (v) the exact event order of a prompt refusal, (vi) the terminal
 * state and error text, (vii) the error snapshot's write-once fields, (viii) a SET_CUR transfer
 * that throws, (ix) the wire shape of the SET_CUR and the first GET_CUR, (x) a bound profile that
 * is not the selected one stops the session before any rate request, (xi) a spec that names the
 * bound profile proceeds to the rate request (G3: the bound-equals-selected check).
 *
 * Timing: each case that runs the real read series takes about half a second of real time and
 * the no-response case one second. The series cases script a stuck 48 000 Hz report, so their
 * verdict is REFUSED whatever the timing of the individual reads, and none asserts a read count
 * (a stall of 475 ms or more between the first read and the deadline check leaves one read and
 * the same verdict). The remaining residual, declared: the prompt-refusal case flips to
 * NO_RESPONSE only on a stall of 900 ms or more between the two adjacent clock reads that
 * measure its SET_CUR (the kind is elapsed-keyed at `SetCurWitness.NO_RESPONSE_ELAPSED_FLOOR_MS`).
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in
 * the TA3 lines are its §6 invariants).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ScriptedUsbDeviceConnectionShadow::class])
class PacedStreamingSessionRefusedChainTest {

    /** Records every call the session makes of its sink, in order, into the shared [events] log. */
    private class RecordingUsbByteSink(private val events: MutableList<String>) : UsbByteSink {
        var openCount = 0
        var closeCount = 0
        var writeCount = 0
        var notifySetCurCount = 0
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {
            openCount++
            events += "sink.open(fd=$deviceFd)"
        }
        override fun notifySetCurResult(succeeded: Boolean) {
            notifySetCurCount++
            events += "sink.notifySetCurResult($succeeded)"
        }
        override fun write(buffer: PackedAudioBuffer) {
            writeCount++
            events += "sink.write"
        }
        override fun close() {
            closeCount++
            events += "sink.close"
        }
        override fun diagnostics(): TransportDiagnostics {
            events += "sink.diagnostics"
            return TransportDiagnostics()
        }
    }

    private class FakeFloatSource(
        override val sampleRateHz: Int = 44_100,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 24,
    ) : PcmFloatSource {
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    /** One constructed session with the objects the assertions inspect. */
    private class Rig(
        val session: PacedStreamingSession,
        val sink: RecordingUsbByteSink,
        val events: List<String>,
        val calls: List<ControlTransferCall>,
    )

    private fun profile() = DescriptorProfile(
        interfaceNumber = INTERFACE_NUMBER,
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
        isUac1 = true,
        endpointSamplingFreqControl = true,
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

    /** An audio streaming interface (class AUDIO, subclass 2) with the profile's interface id. */
    private fun audioStreamingInterface(): UsbInterface = ReflectionHelpers.callConstructor(
        UsbInterface::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, INTERFACE_NUMBER),
        ClassParameter.from(Int::class.javaPrimitiveType, 1),
        ClassParameter.from(String::class.java, "AS"),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
        ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
        ClassParameter.from(Int::class.javaPrimitiveType, 0),
    )

    private fun usbDevice(interfaces: List<UsbInterface>): UsbDevice {
        val device = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", interfaces.toTypedArray())
        return device
    }

    private fun rig(
        interfaces: List<UsbInterface> = listOf(audioStreamingInterface()),
        claimResult: Boolean = true,
        setCurResult: Int = 3,
        setCurTimesOut: Boolean = false,
        setCurThrows: Boolean = false,
        getCurAnswers: List<Int?> = listOf(null),
        selectedSpec: StreamSpec = spec(),
    ): Rig {
        val device = usbDevice(interfaces)
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java,
            ClassParameter.from(UsbDevice::class.java, device),
        )
        val events: MutableList<String> = CopyOnWriteArrayList()
        val shadow = Shadow.extract<ScriptedUsbDeviceConnectionShadow>(connection)
        shadow.events = events
        shadow.claimResult = claimResult
        shadow.setCurResult = setCurResult
        shadow.setCurTimesOut = setCurTimesOut
        shadow.setCurThrows = setCurThrows
        shadow.getCurAnswers = getCurAnswers
        val sink = RecordingUsbByteSink(events)
        val session = PacedStreamingSession(
            device = device,
            connection = connection,
            profile = profile(),
            spec = selectedSpec,
            source = FakeFloatSource(),
            sink = sink,
            targetFrames = 200_000L,
            wakeLock = null,
            postSetCurDelayOverrideMs = 0L,
        )
        return Rig(session, sink, events, shadow.calls)
    }

    /** The witness of the error-path snapshot, which every refusal arm must have published. */
    private fun Rig.refusedWitness(): SetCurWitness {
        val snapshot = checkNotNull(session.snapshots.value) { "no error-path snapshot was published" }
        return checkNotNull(snapshot.session.setCurWitness) { "the error-path snapshot carries no witness" }
    }

    /**
     * TA1: runs the real `PacedStreamingSession.start()` against a connection whose SET_CUR
     *   transfer fails at once (result -1); asserts the session ended in ERROR, the error-path
     *   snapshot carries a witness whose verdict is Refused(TRANSFER_REFUSED, no reported rate)
     *   with setCurRc -1, no reads and no settle (the kind is decided from elapsed time against
     *   the 900 ms floor `SetCurWitness.NO_RESPONSE_ELAPSED_FLOOR_MS`, so a transfer that failed
     *   at once reads as TRANSFER_REFUSED, not NO_RESPONSE).
     * TA2: when a USB DAC (or the bridge in front of it) rejects the sample-rate request at
     *   once, the track fails straight away with the "refused the sample rate request" banner
     *   and the dossier keeps what was asked and what came back.
     * TA3: INV-RR-1.1 (rc other than 3 is a refusal with no read series; the kind is decided from
     *   elapsed time) and INV-RR-1.2 (the record is written once, before the throw).
     */
    @Test
    fun `a SET_CUR transfer that fails at once ends the session in ERROR with a TRANSFER_REFUSED record and no reads`() {
        val rig = rig(setCurResult = -1)
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        val witness = rig.refusedWitness()
        assertEquals(SetCurWitnessVerdict.Refused(SetCurRefusalKind.TRANSFER_REFUSED, null), witness.verdict)
        assertEquals(REQUESTED_HZ, witness.requestedRateHz)
        assertEquals(-1, witness.setCurRc)
        assertTrue("no read series after a refused transfer", witness.reads.isEmpty())
        assertEquals("no settle is slept on a refused transfer", 0L, witness.settleMs)
    }

    /**
     * TA1: runs the real `start()` against a connection that accepts the SET_CUR and then reports
     *   48 000 Hz on every GET_CUR for a requested 44 100 Hz, in real time, so the whole read
     *   series runs to its 500 ms budget (`SetCurWitness.READ_SERIES_BUDGET_MS`); asserts the
     *   session ended in ERROR, the witness is Refused(REPORTED_DIFFERENT_RATE) carrying 48 000
     *   as the reported rate, and every read is 48 000. No read-count floor is asserted: a
     *   scheduling stall of 475 ms or more between the first read and the deadline check leaves
     *   a single read with the verdict unchanged (a stuck mismatch is decided at the deadline
     *   whatever the timing), so a floor would only add a flake. That no read is issued at or
     *   after the deadline is pinned with a fake clock in `Uac1StreamConfiguratorTest`, not here,
     *   where a stall between the deadline check and the clock read could trip it.
     * TA2: when a USB DAC (or the bridge in front of it) answers a sample-rate request by
     *   reporting a different rate, the track fails with the "reported a different sample rate"
     *   banner after a short wait, and the dossier shows every reading the device gave.
     * TA3: INV-RR-1.1 rule 5 (at the deadline the last informative read decides; a mismatch is
     *   REFUSED).
     */
    @Test
    fun `a device that keeps reporting another rate ends the session in ERROR with a REPORTED_DIFFERENT_RATE record after the real series`() {
        val rig = rig(getCurAnswers = listOf(48_000))
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        val witness = rig.refusedWitness()
        assertEquals(SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, 48_000), witness.verdict)
        assertTrue("every read reported the other rate", witness.reads.all { it.rawHz == 48_000 })
    }

    /**
     * TA1: runs the real `start()` against a connection whose SET_CUR transfer blocks for the
     *   `timeout` argument it is given (`Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS`, 1 000 ms
     *   of real time) and then returns -1, what usbfs yields after the full interval
     *   (`devio.c` :1154-1163, returned at :1263) and what Android passes to the app unchanged
     *   (`usbhost.c` :662; `android_hardware_UsbDeviceConnection.cpp` :179-186); asserts the
     *   session ended in ERROR and the witness is Refused(NO_RESPONSE) with setCurRc -1,
     *   setCurElapsedMs of at least 1 000 and no reads. The production kind is decided from
     *   elapsed time alone, against the 900 ms floor `SetCurWitness.NO_RESPONSE_ELAPSED_FLOOR_MS`.
     * TA2: when a USB DAC (or the bridge in front of it) never answers the sample-rate request,
     *   the track fails with the "did not answer" banner rather than the "refused" one, since
     *   silence is not a refusal the Engine witnessed.
     * TA3: INV-RR-1.4 (the no-response summary is an inference from elapsed time) and INV-RR-1.1.
     */
    @Test
    fun `a SET_CUR transfer that blocks to its timeout and returns -1 ends the session in ERROR with a NO_RESPONSE record`() {
        val rig = rig(setCurTimesOut = true)
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        val witness = rig.refusedWitness()
        assertEquals(SetCurWitnessVerdict.Refused(SetCurRefusalKind.NO_RESPONSE, null), witness.verdict)
        assertEquals(-1, witness.setCurRc)
        assertTrue(
            "the transfer blocked to its ${Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS} ms timeout: ${witness.setCurElapsedMs}",
            witness.setCurElapsedMs >= Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS,
        )
        assertTrue(witness.reads.isEmpty())
    }

    /**
     * TA1: runs the real `start()` with a device that exposes no audio streaming interface;
     *   asserts the session ended in ERROR with a message naming the failed claim, the sink was
     *   never opened or closed, no interface was claimed or released, no transfer was issued,
     *   and the error-path snapshot carries no witness (the refusal arm was never reached).
     * TA2: when the DAC cannot be claimed, the track fails with an error that does not mention a
     *   sample-rate refusal, and nothing was left half-open for the next track.
     * TA3: no invariant of the Ancient Voice Coda covers this pre-open arm (its Invariant 7 is
     *   the post-open UAC1 throw, pinned by the refusal and throwing-transfer cases below); the
     *   property is pinned here: `sinkOpened` is set only after `sink.open()`, so a claim failure
     *   closes nothing that was never opened.
     */
    @Test
    fun `a device with no audio streaming interface fails the claim before the sink is opened and releases nothing`() {
        val rig = rig(interfaces = emptyList())
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        val error = checkNotNull(rig.session.lastError())
        assertTrue("the error names the failed claim: $error", error.contains("USB claim interface failed"))
        assertEquals("the sink was never opened", 0, rig.sink.openCount)
        assertEquals("a sink that was never opened is not closed", 0, rig.sink.closeCount)
        assertTrue(
            "no interface was claimed, released or controlled: ${rig.events}",
            rig.events.none { it.startsWith("connection.") },
        )
        assertNull("the refusal arm was never reached", rig.session.snapshots.value?.session?.setCurWitness)
    }

    /**
     * TA1: runs the real `start()` with a device that exposes the audio streaming interface but a
     *   connection whose `claimInterface` returns false; asserts ERROR with the claim-failure
     *   message, the claim attempted once, the sink never opened or closed, and the interface
     *   never released (it was never claimed).
     * TA2: when the DAC is held by something else and the Engine cannot claim it, the track fails
     *   with a claim error, and the Engine does not release a device it never held.
     * TA3: no invariant of the Ancient Voice Coda covers this pre-open arm (its Invariant 7 is
     *   the post-open UAC1 throw); the property is pinned here: the claim loop adds an interface
     *   to the released set only when `claimInterface` returned true.
     */
    @Test
    fun `an interface the connection refuses to claim fails the claim before the sink is opened and releases nothing`() {
        val rig = rig(claimResult = false)
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertTrue(checkNotNull(rig.session.lastError()).contains("USB claim interface failed"))
        assertEquals(1, rig.events.count { it.startsWith("connection.claimInterface") })
        assertEquals(0, rig.sink.openCount)
        assertEquals(0, rig.sink.closeCount)
        assertEquals(0, rig.events.count { it.startsWith("connection.releaseInterface") })
    }

    /**
     * TA1: runs the real `start()` through a prompt SET_CUR refusal and asserts the EXACT ordered
     *   event log shared by the connection and the sink: claim, `sink.open`, the SET_CUR transfer,
     *   the error-path snapshot's `sink.diagnostics`, `sink.close`, then `releaseInterface` --
     *   so the sink is opened once, closed once, closed BEFORE the interface is released, and
     *   `notifySetCurResult` and `write` are never reached.
     * TA2: after a track fails on a sample-rate refusal the DAC is handed back cleanly: the
     *   Engine stops sending to it before letting go of it, so the next track can claim it
     *   without finding a half-running stream.
     * TA3: the refused path's order under Ancient Voice Coda Invariant 7 (cleanup on a UAC1
     *   throw) and the `finally` contract, close the sink before releasing interfaces, in
     *   `PacedStreamingSession`. This case does NOT pin the position of the `sinkOpened = true`
     *   hoist (R12): the refusal is returned in-band, so the sink is closed whether the hoist
     *   sits above or below the configurator. That position is pinned by
     *   `ReportedRateSourceGrepTest` (a) as text and by the throwing-transfer case below as
     *   behaviour.
     */
    @Test
    fun `the sink is opened once and closed before the interface is released when the refusal throws`() {
        val rig = rig(setCurResult = -1)
        rig.session.start()

        assertEquals(
            listOf(
                "connection.claimInterface(id=$INTERFACE_NUMBER)",
                "sink.open(fd=${ScriptedUsbDeviceConnectionShadow.FILE_DESCRIPTOR})",
                "connection.controlTransfer(SET_CUR)",
                "sink.diagnostics",
                "sink.close",
                "connection.releaseInterface(id=$INTERFACE_NUMBER)",
            ),
            rig.events,
        )
        assertEquals(1, rig.sink.openCount)
        assertEquals(1, rig.sink.closeCount)
        assertEquals(0, rig.sink.notifySetCurCount)
        assertEquals(0, rig.sink.writeCount)
    }

    /**
     * TA1: runs the real `start()` against a device that reports 48 000 Hz on every GET_CUR for a
     *   requested 44 100 Hz (a stuck mismatch, decided at the series deadline whatever the timing
     *   of the individual reads); asserts the session state is ERROR, `terminalOutcome()` is
     *   ERROR, and `lastError()` equals
     *   `"IllegalStateException: "` plus `SetCurRefusalCopy.rawMessage` for the kind, the
     *   requested and reported rates and the `endpoint=0x1 rc=3` locator, and that
     *   `SetCurRefusalCopy.summarize` of it yields the "reported a different sample rate"
     *   summary with the SET_CUR_REJECTED code.
     * TA2: when a USB DAC reports a different rate than the one requested, the track ends as a
     *   failed track carrying the "reported a different sample rate" banner, with the requested
     *   and reported rates in the expanded detail.
     * TA3: INV-RR-1.4 (copy truth: the kind-marked raw message is what both humanizers decode;
     *   the leading class name is what the real catch site produces) and INV-RR-1.1 rule 5 (at
     *   the deadline the last informative read decides; a mismatch is REFUSED).
     */
    @Test
    fun `the terminal state is ERROR and the last error is the production-shaped refusal copy`() {
        val rig = rig(getCurAnswers = listOf(48_000))
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertEquals(SessionOutcome.ERROR, rig.session.terminalOutcome())
        val expected = "IllegalStateException: " + SetCurRefusalCopy.rawMessage(
            kind = SetCurRefusalKind.REPORTED_DIFFERENT_RATE,
            requestedRateHz = REQUESTED_HZ,
            reportedRateHz = 48_000,
            where = "endpoint=0x1 rc=3",
        )
        assertEquals(expected, rig.session.lastError())
        val (summary, code) = SetCurRefusalCopy.summarize(checkNotNull(rig.session.lastError()))
        assertEquals(SetCurRefusalCopy.SUMMARY_REPORTED_DIFFERENT_RATE, summary)
        assertEquals(ErrorCode.SET_CUR_REJECTED, code)
    }

    /**
     * TA1: runs the real `start()` through the same stuck-mismatch refusal and reads
     *   `snapshots.value.session`, the error-path snapshot, asserting the clock-adjacent fields
     *   the write-once block assigned before the throw: setCurWitness is the refused record
     *   (Refused(REPORTED_DIFFERENT_RATE, 48 000), requested 44 100, setCurRc 3, every read
     *   48 000; no read-count floor, for the reason given at the stuck-mismatch case above),
     *   setCurSucceeded false, setCurResultCode 3, uac1RateSwitchAcceptedHz 0,
     *   clockReadbackRateHz 48 000 (the last informative read), clockReadbackMatch false, and the
     *   UAC2-only fields (selector counts, clockValidPollResult UNSUPPORTED, clockValidPollElapsedMs 0)
     *   at their inert values. The write-once block assigns the last two on the refused arm (the
     *   UAC1 path has no UAC2 outcome), so they are asserted as written, not merely as initial.
     * TA2: after a failed track, the diagnostics report a listener exports shows the rate the
     *   device actually reported and the full refusal record, never a default-looking report
     *   that hides the fault.
     * TA3: Fresh Witness INV-5 (every clock-adjacent field the periodic snapshot assigns is
     *   assigned identically on the error path; `memory/completed/campaign_rite_of_the_fresh_witness.md`
     *   :76), Ancient Voice Coda Invariant 4 (shared fields write-once, no lie window) and
     *   INV-RR-1.2 (the record is written once, before the throw).
     */
    @Test
    fun `the error snapshot carries the refused witness and the write-once fields - no lie window`() {
        val rig = rig(getCurAnswers = listOf(48_000))
        rig.session.start()

        val diagnostics = checkNotNull(rig.session.snapshots.value).session
        val witness = checkNotNull(diagnostics.setCurWitness) { "the error snapshot carries no witness" }
        assertEquals(SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, 48_000), witness.verdict)
        assertEquals(REQUESTED_HZ, witness.requestedRateHz)
        assertEquals(3, witness.setCurRc)
        assertTrue("every read reported the other rate", witness.reads.all { it.rawHz == 48_000 })

        assertEquals("the refused outcome is not a success", false, diagnostics.setCurSucceeded)
        assertEquals("the SET_CUR result code is written before the throw", 3, diagnostics.setCurResultCode)
        assertEquals("a refusal accepts no rate", 0, diagnostics.uac1RateSwitchAcceptedHz)
        assertEquals("the flat readback is the last informative read", 48_000, diagnostics.clockReadbackRateHz)
        assertEquals(false, diagnostics.clockReadbackMatch)
        assertEquals(0, diagnostics.selectorControlsIssued)
        assertEquals(0, diagnostics.selectorControlsFailed)
        assertEquals(ClockValidPollResult.UNSUPPORTED, diagnostics.clockValidPollResult)
        assertEquals(0L, diagnostics.clockValidPollElapsedMs)
    }

    /**
     * TA1: runs the real `start()` against a connection whose SET_CUR `controlTransfer` throws a
     *   RuntimeException (the configurator does not catch it); asserts the throw propagates
     *   inside `start()` into its catch, the session ends in ERROR with the exception's message,
     *   the sink is opened once and closed once, `sink.close` appears in the event log BEFORE
     *   `releaseInterface`, and no witness was written (the throw precedes the write-once block).
     * TA2: if the connection to a USB DAC fails unexpectedly in the middle of asking for a sample
     *   rate, the track fails at once and the DAC is handed back cleanly - the Engine stops
     *   sending to it before letting go of it - so the next track can claim it without finding
     *   a half-running stream.
     * TA3: Ancient Voice Coda Invariant 7 and R12 (`sinkOpened = true` hoisted above the UAC1
     *   configurator so the `finally` closes the sink when the configurator itself throws) and
     *   the `finally` contract, close the sink before releasing interfaces, in
     *   `PacedStreamingSession`. This is the behavioural pin of the hoist position;
     *   `ReportedRateSourceGrepTest` (a) pins it as text.
     */
    @Test
    fun `a throw out of the SET_CUR transfer still closes the sink before the interface is released`() {
        val rig = rig(setCurThrows = true)
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        val error = checkNotNull(rig.session.lastError())
        assertTrue(
            "the configurator's throw reached the session's catch: $error",
            error.contains("RuntimeException") && error.contains(ScriptedUsbDeviceConnectionShadow.SCRIPTED_THROW_MESSAGE),
        )
        val closeAt = rig.events.indexOf("sink.close")
        val releaseAt = rig.events.indexOf("connection.releaseInterface(id=$INTERFACE_NUMBER)")
        assertTrue("the sink was closed: ${rig.events}", closeAt >= 0)
        assertTrue("the interface was released: ${rig.events}", releaseAt >= 0)
        assertTrue("sink.close precedes releaseInterface: ${rig.events}", closeAt < releaseAt)
        assertEquals(1, rig.sink.openCount)
        assertEquals(1, rig.sink.closeCount)
        assertNull("the throw precedes the write-once block", rig.session.snapshots.value?.session?.setCurWitness)
    }

    /**
     * TA1: runs the real `start()` through the stuck-mismatch refusal and asserts the
     *   `controlTransfer` calls the session made, argument by argument: exactly one SET_CUR with
     *   requestType 0x22, request 0x01, value 0x0100, index equal to the profile's endpoint
     *   address (0x01), length 3, a 3-byte little-endian buffer of 44 100 Hz (0x44 0xAC 0x00)
     *   and timeout 1 000; and, as the next call, the first GET_CUR with requestType 0xA2,
     *   request 0x81, value 0x0100, the same index, length 3 and timeout 1 000.
     * TA2: when the Engine asks a USB DAC for a sample rate it addresses the request to the
     *   audio endpoint it is streaming to, in the form the device understands, so the device
     *   changes rate (or refuses) for the right reason; a request addressed to some other
     *   endpoint could not change the stream's rate, so the track would play at a rate other
     *   than the one asked for.
     * TA3: USB Audio 1.0 Tables 5-56 (Set Endpoint Control Request,
     *   `memory/reference_uac1_spec_audio10_extracted.txt` :5434), 5-57 (Get, :5460) and 5-58
     *   (Sampling Frequency Control Parameter Block, :5501: 3 bytes), with the request codes of
     *   Table A-9 (:5748: SET_CUR 0x01, GET_CUR 0x81) and the control selector of Table A-19
     *   (:5945: SAMPLING_FREQ_CONTROL 0x01, sent as the high byte of wValue). Complements
     *   `Uac1StreamConfiguratorTest`'s wire test, which drives the lambda seam; this case
     *   reaches the endpoint index through the public overload and the real `controlTransfer`
     *   argument order.
     */
    @Test
    fun `the SET_CUR and the first GET_CUR carry the endpoint control request shape to the profile's endpoint`() {
        val rig = rig(getCurAnswers = listOf(48_000))
        rig.session.start()

        val endpoint = profile().endpointAddress
        val setCurs = rig.calls.filter { it.requestType == Uac1EndpointSetCurHelper.SET_CUR_REQUEST_TYPE }
        assertEquals("exactly one SET_CUR per open", 1, setCurs.size)
        assertEquals(
            ControlTransferCall(
                requestType = 0x22,
                request = 0x01,
                value = 0x0100,
                index = endpoint,
                buffer = listOf(0x44.toByte(), 0xAC.toByte(), 0x00.toByte()),
                length = 3,
                timeout = 1_000,
            ),
            setCurs.single(),
        )
        assertEquals("the SET_CUR is the first transfer", setCurs.single(), rig.calls.first())
        assertEquals(
            ControlTransferCall(
                requestType = 0xA2,
                request = 0x81,
                value = 0x0100,
                index = endpoint,
                buffer = listOf(0.toByte(), 0.toByte(), 0.toByte()),
                length = 3,
                timeout = 1_000,
            ),
            rig.calls[1],
        )
    }

    private companion object {
        const val INTERFACE_NUMBER = 1
        const val REQUESTED_HZ = 44_100
    }

    /**
     * TA1: runs the real `start()` with a spec that names alt 1 on endpoint 0x02 while the session is
     *   bound to the profile on alt 1, endpoint 0x01 (the shape of two interfaces sharing an alt
     *   number); asserts the session ended in ERROR, `lastError()` equals `"IllegalStateException: "`
     *   plus the exact bound-versus-selected message, no control transfer was issued at all (the
     *   check precedes the rate request), the sink was opened once and closed once with `sink.close`
     *   before `releaseInterface`, `notifySetCurResult` was never called, and the error snapshot
     *   carries no witness (a throw before the write-once leaves the clock fields at their defaults).
     * TA2: if the Engine is about to play through a different stream than the one it chose, the track
     *   stops at once with an error that names both streams, the DAC is handed back cleanly, and,
     *   for a DAC that takes its rate on the endpoint, no rate request is sent to the wrong stream.
     * TA3: INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:153`, bound = selected,
     *   asserted after the sink is open and before the rate request) and Ancient Voice Coda R12 (the
     *   `sinkOpened` hoist: the throw lands after it, so the `finally` closes the sink).
     */
    @Test
    fun `a bound profile that is not the selected one stops the session before any rate request`() {
        val rig = rig(selectedSpec = spec().copy(alternateSetting = 1, endpointAddress = 0x02))
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertEquals(
            "IllegalStateException: Bound profile is not the selected one: " +
                "bound iface $INTERFACE_NUMBER alt 1 endpoint 0x01, selected alt 1 endpoint 0x02",
            rig.session.lastError(),
        )
        assertTrue("no control transfer reached the device: ${rig.calls}", rig.calls.isEmpty())
        assertEquals(1, rig.sink.openCount)
        assertEquals(1, rig.sink.closeCount)
        assertEquals(0, rig.sink.notifySetCurCount)
        val closeAt = rig.events.indexOf("sink.close")
        val releaseAt = rig.events.indexOf("connection.releaseInterface(id=$INTERFACE_NUMBER)")
        assertTrue("sink.close precedes releaseInterface: ${rig.events}", closeAt in 0 until releaseAt)
        assertNull("the throw precedes the write-once block", rig.session.snapshots.value?.session?.setCurWitness)
    }

    /**
     * TA1: runs the real `start()` with a spec that names the bound profile's own identity (alt 1,
     *   endpoint 0x01) and a SET_CUR that fails at once; asserts the session reached the rate request
     *   (exactly one control transfer, a TRANSFER_REFUSED witness) and its error is the rate refusal,
     *   not the bound-versus-selected message.
     * TA2: when the Engine's chosen stream is the stream it opened, the Engine goes on to ask the
     *   DAC for its rate, and the session's error is the rate refusal, not a stream mismatch.
     * TA3: INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:153`) and INV-RR-3.1
     *   (`:150`, off-predicate verbatim: an agreeing spec changes nothing downstream).
     */
    @Test
    fun `a spec that names the bound profile's identity proceeds to the rate request`() {
        val rig = rig(setCurResult = -1, selectedSpec = spec().copy(alternateSetting = 1))
        rig.session.start()

        assertEquals(SessionState.ERROR, rig.session.state.value)
        assertEquals("exactly one SET_CUR reached the device", 1, rig.calls.size)
        assertEquals(
            SetCurWitnessVerdict.Refused(SetCurRefusalKind.TRANSFER_REFUSED, null),
            rig.refusedWitness().verdict,
        )
        assertTrue(checkNotNull(rig.session.lastError()).contains(SetCurRefusalCopy.RAW_FRAGMENT))
    }
}
