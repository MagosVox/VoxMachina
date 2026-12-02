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
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Shaped Bit, Gate 2-B (fixup ITEM 14 and its coda) - the periodic snapshot is emitted on
 * STARVED iterations of the pacing loop, at the loop's 100 ms cadence, in the MODULATED domain ONLY. The
 * REAL [PacedStreamingSession.start] runs on a worker thread over a scripted connection that VERIFIES the
 * rate (the UAC1 SET_CUR is accepted and read back), a recording INLINE sink, and a source that never
 * delivers a frame - so every iteration of the main loop is `Starved`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 *
 * Seams (declared): the Robolectric sdk-33 runner; the [UsbDevice] built by reflection to carry one audio
 * streaming interface and the scripted connection ([ScriptedUsbDeviceConnectionShadow]), exactly as
 * [PacedStreamingSessionRefusedChainTest] builds them; the sink is the INLINE strategy (a
 * `NativeUsbByteSink` is JNI); the never-delivering sources are fakes. The reservoir-specific line of the
 * Starved branch (the fill read) is the only part not driven here; the snapshot emission it precedes is
 * strategy-independent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ScriptedUsbDeviceConnectionShadow::class])
class PacedStreamingSessionStarvedSnapshotTest {

    private class CountingSink : UsbByteSink {
        @Volatile var writes = 0
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {}
        override fun notifySetCurResult(succeeded: Boolean) {}
        override fun write(buffer: PackedAudioBuffer) { writes++ }
        override fun close() {}
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()
    }

    private class NeverDeliversSource(
        override val sampleRateHz: Int = 44_100,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 24,
    ) : PcmFloatSource {
        val reads = AtomicInteger(0)
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            reads.incrementAndGet()
            return 0
        }
        override fun close() {}
    }

    private fun profile() = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3,
        bitResolution = 24, maxPacketSize = 294, sampleRates = setOf(44_100), isUac1 = true,
        endpointSamplingFreqControl = true,
    )

    private fun spec() = StreamSpec(
        sampleRateHz = 44_100, channelCount = 2, subslotSize = 3, bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 294,
    )

    private fun audioStreamingInterface(): UsbInterface = ReflectionHelpers.callConstructor(
        UsbInterface::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, 1),
        ClassParameter.from(Int::class.javaPrimitiveType, 1),
        ClassParameter.from(String::class.java, "AS"),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
        ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
        ClassParameter.from(Int::class.javaPrimitiveType, 0),
    )

    /** The PCM (FLOAT32, non-modulated) session over a source that never delivers. */
    private fun pcmSession(sink: CountingSink, source: NeverDeliversSource): PacedStreamingSession {
        val device: UsbDevice = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(audioStreamingInterface()))
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val events: MutableList<String> = CopyOnWriteArrayList()
        val shadow = Shadow.extract<ScriptedUsbDeviceConnectionShadow>(connection)
        shadow.events = events
        shadow.getCurAnswers = listOf(44_100)
        return PacedStreamingSession(
            device = device, connection = connection, profile = profile(), spec = spec(),
            source = source, sink = sink, targetFrames = 200_000L,
            wakeLock = null, postSetCurDelayOverrideMs = 0L,
        )
    }

    /** The modulated (DSD_MODULATED) session over a reader that never delivers. */
    private fun modulatedSession(
        sink: ModulatedSessionRig.RecordingSink,
        dsd: ModulatedSessionRig.NeverDeliversDsd,
    ): PacedStreamingSession {
        val (device, connection) = ModulatedSessionRig.deviceAndConnection(ModulatedSessionRig.DSD64_FRAME_RATE_HZ)
        return PacedStreamingSession(
            device = device, connection = connection, profile = ModulatedSessionRig.dsdProfile(),
            spec = ModulatedSessionRig.dsdSpec(), sink = sink, targetFrames = 200_000L,
            wakeLock = null, postSetCurDelayOverrideMs = 0L,
            pipelineDomain = PipelineDomain.DSD_MODULATED, dsdByteSource = dsd,
        )
    }

    /** Waits (bounded) until [condition] holds; returns whether it did. */
    private fun await(seconds: Long, condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < end && !condition()) Thread.sleep(5)
        return condition()
    }

    /**
     * TA1 (what tested): With the rate verified and a DSD reader that never delivers a byte, the running
     *   MODULATED-domain session publishes a NEW snapshot (a distinct value of `snapshots`) at about the
     *   100 ms cadence while starving: once the loop is demonstrably polling the starved reader (at least
     *   20 reads), sampling `snapshots` every 10 ms for 1.5 s of real time observes at least 8 distinct
     *   snapshots with `emptyReadCount` strictly increasing across them (hand-figured floor: 1.5 s /
     *   100 ms = 15 emissions, the floor of 8 leaves a 47 % scheduling margin), and the largest gap
     *   between consecutive distinct snapshots is under 400 ms. Without the emission on the Starved
     *   branch the count is 0 after the first (pre-roll) snapshot.
     * TA2 (user-observable): While a modulated track is starving, the modulator-cost watch keeps seeing
     *   the session, so a certain cost starvation reaches the step-down and its bubble instead of the
     *   Engine going blind exactly while the transport starves.
     * TA3 (semantics): `diag.T2` of `Doctrine/diagnostic_surface_charter.md` (the periodic tier publishes at the
     *   100 ms cadence during streaming), held on the Starved branch for the modulated domain: the
     *   Starved-branch emission of `PacedStreamingSession` (the "MODULATED DOMAIN ONLY" block, at the loop's `lastSnapshotMs >= 100`
     *   cadence); the Starved regime samples are the cost watch's evidence (`ModulatorCostPolicy`).
     */
    @Test
    fun `a starving modulated session keeps publishing its snapshot at the loop cadence`() {
        val dsd = ModulatedSessionRig.NeverDeliversDsd()
        val sink = ModulatedSessionRig.RecordingSink()
        val session = modulatedSession(sink, dsd)

        val worker = Thread({ session.start() }, "starved-snapshot-session")
        worker.start()
        try {
            val seen = ArrayList<SessionSnapshot>()
            var last: SessionSnapshot? = null
            val stampsMs = ArrayList<Long>()
            assertTrue(
                "the loop must be polling the starved reader (reads=${dsd.reads})",
                await(10) { dsd.reads >= 20 },
            )
            val windowEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500)
            while (System.nanoTime() < windowEnd) {
                val s = session.snapshots.value
                if (s != null && s !== last) {
                    seen += s
                    stampsMs += System.nanoTime() / 1_000_000L
                    last = s
                }
                Thread.sleep(10)
            }
            assertTrue("at least 8 distinct snapshots in 1.5 s while starving, saw ${seen.size}", seen.size >= 8)
            val counts = seen.map { it.session.emptyReadCount }
            assertTrue("emptyReadCount strictly increases across snapshots: $counts", counts.zipWithNext().all { (a, b) -> b > a })
            val maxGap = stampsMs.zipWithNext().maxOf { (a, b) -> b - a }
            assertTrue("largest gap between distinct snapshots was $maxGap ms", maxGap < 400L)
            assertNotNull(session.snapshots.value)
            assertEquals("the starving session wrote its silence (INLINE)", true, sink.writes > 0)
        } finally {
            session.stop()
            worker.join(10_000)
        }
    }

    /**
     * TA1 (what tested): CONTROL. A NON-modulated (FLOAT32) session over a source that never delivers a
     *   frame, with the same verified rate: once the loop is demonstrably starving (at least 40 source
     *   reads) the current `snapshots` value is captured; over the next 1.5 s of real time the loop keeps
     *   polling the source (at least 20 further reads) while `snapshots.value` remains the identical
     *   object - the Starved branch publishes NO snapshot for a session outside the modulated domain.
     * TA2 (user-observable): A starving PCM or DSD-file session behaves exactly as before the modulated
     *   family: the Annex distress canary is not fed a stream of all-starved samples that would reset its
     *   sustained timer, and the position projection and next-track timing keep following the
     *   transport's own depth.
     * TA3 (semantics): The domain gate on the Starved-branch emission of `PacedStreamingSession` (Gate 2-B
     *   ITEM 14 coda, blast-radius cure): the snapshot stream reaches every session's consumers, among them
     *   `DistressCanary`, which requires lateDelta > 0 AND emptyDelta > 0 AND starvationDelta > 0 in one
     *   sample; a non-modulated session's snapshot behaviour is byte-identical to before the rite.
     */
    @Test
    fun `a starving non-modulated session publishes no starved snapshot - the domain gate`() {
        val source = NeverDeliversSource()
        val sink = CountingSink()
        val session = pcmSession(sink, source)

        val worker = Thread({ session.start() }, "starved-control-session")
        worker.start()
        try {
            assertTrue(
                "the loop must be polling the starved source (reads=${source.reads.get()})",
                await(10) { source.reads.get() >= 40 },
            )
            val baseline = session.snapshots.value
            val readsAtBaseline = source.reads.get()
            val windowEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500)
            while (System.nanoTime() < windowEnd) {
                assertSame("a non-modulated starving session must publish no snapshot", baseline, session.snapshots.value)
                Thread.sleep(10)
            }
            assertTrue(
                "the loop kept starving through the window (reads ${source.reads.get() - readsAtBaseline})",
                source.reads.get() - readsAtBaseline >= 20,
            )
            assertEquals("the starving session wrote its silence (INLINE)", true, sink.writes > 0)
        } finally {
            session.stop()
            worker.join(10_000)
        }
    }
}
