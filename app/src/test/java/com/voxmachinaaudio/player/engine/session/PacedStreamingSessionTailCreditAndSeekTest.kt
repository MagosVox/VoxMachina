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
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Rite of the Anchored Ceiling, campaign close: the REAL pacing loop ([PacedStreamingSession.start], FLOAT32, not bit-perfect) with a room in the chain. B5: the
 * listening credit handed to the scrobble listener stops at a KNOWN declared end (the room's decay past it credits 0), credits every frame mid-track and across a
 * gapless join, and credits every frame when the duration is unknown (target 0). B3, seek site 1: a seek while the tail is armed, taking the DIRECT buffer reset
 * (the session holds the float pipeline buffer), releases the EQ's and the room's held edges with no read returning frames.
 *
 * DECLARED SEAMS (the PacedStreamingSessionStarvedSnapshotTest rig): the Robolectric sdk-33 runner; the [UsbDevice] built by reflection with one audio streaming
 * interface and the scripted connection that verifies 44,100 Hz ([ScriptedUsbDeviceConnectionShadow]); the INLINE sink (a NativeUsbByteSink is JNI, so the
 * reservoir strategy and Phase 2 are not reached); the room's native layer is [SparseRoomOps]; the EQ is the real processor's JVM fallback (its hold flag is real,
 * its tail 0). The gapless join is the REAL [SwappablePcmSource] drain-swap whose commit callback calls `extendTargetFrames` synchronously inside the read, as
 * QueueEventBridge's commit callback does (`session.extendTargetFrames(durationFrames)` when not in the drain phase).
 *
 * Hand figures at 44,100 Hz: a 4,096-tap room at block 1,024 owes 1,024 + 4,096 - 1 = 5,119 frames; content 8,820 frames (200 ms); a 131,072-tap room owes 132,095 (about 3 s).
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ScriptedUsbDeviceConnectionShadow::class])
class PacedStreamingSessionTailCreditAndSeekTest {

    private class InertSink : UsbByteSink {
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {}
        override fun notifySetCurResult(succeeded: Boolean) {}
        override fun write(buffer: PackedAudioBuffer) {}
        override fun close() {}
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()
    }

    /** One callback: the session's framesEmitted when the credit was handed over (already advanced), and the credit in ms. */
    private data class Credit(val emittedAfter: Long, val ms: Long)

    private class RecordingListener : ScrobbleEventListener {
        lateinit var session: PacedStreamingSession
        val credits: MutableList<Credit> = CopyOnWriteArrayList()
        override fun onTrackSessionStarted(meta: ScrobbleMetadata?, startedAt: Instant) {}
        override fun onTrackSessionEnded() {}
        override fun onFramesDelivered(elapsedMs: Long) { credits += Credit(session.framesEmitted, elapsedMs) }
        override fun onSeek() {}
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

    private fun ended(frames: Int, capacity: Int = frames + 64): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = capacity)
        val source = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(frames * 2) { 0.25f }, 0, frames)
        buffer.signalEndOfStream()
        return source
    }

    private fun session(
        source: PcmFloatSource, target: Long, room: ConvolverProcessor, eq: EqProcessor? = null, buffer: PcmFloatBuffer? = null,
    ): PacedStreamingSession {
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
        val shadow = Shadow.extract<ScriptedUsbDeviceConnectionShadow>(connection)
        shadow.events = CopyOnWriteArrayList()
        shadow.getCurAnswers = listOf(44_100)
        return PacedStreamingSession(
            device = device, connection = connection, profile = profile(), spec = spec(),
            source = source, sink = InertSink(), targetFrames = target, wakeLock = null,
            eqProcessor = eq, convolverProcessor = room, bitPerfect = false, floatPipelineBuffer = buffer,
            postSetCurDelayOverrideMs = 0L,
        )
    }

    /** Runs the session to its end on a worker thread (bounded); returns the credits in order. */
    private fun runToEnd(s: PacedStreamingSession): List<Credit> {
        val listener = RecordingListener().also { it.session = s }
        s.scrobbleListener = listener
        val worker = Thread({ s.start() }, "tail-credit-session")
        worker.start()
        try {
            worker.join(20_000)
            assertFalse("the session must run to its end", worker.isAlive)
        } finally {
            s.stop(); worker.join(10_000)
        }
        return listener.credits.toList()
    }

    /** Each credit with the frames its chunk produced (framesEmitted before and after). */
    private fun chunks(credits: List<Credit>): List<Triple<Long, Long, Long>> {
        var prev = 0L
        return credits.map { c -> Triple(prev, c.emittedAfter - prev, c.ms).also { prev = c.emittedAfter } }
    }

    /**
     * TA1 (what tested): content 8,820 frames, target 8,820 (a KNOWN duration), a 4,096-tap room. The loop plays content + the whole tail: the last framesEmitted is
     *   8,820 + 5,119 = 13,939. Every chunk that began BEFORE the target is credited its frames (ms = frames x 1,000 / 44,100; the chunk size is asserted to be 441, so
     *   each is exactly 10 ms) and none straddles the target; every chunk that began AT or PAST it (the room's decay) is credited 0, and those chunks hold exactly the
     *   5,119 tail frames. The credited total is 8,820 frames = 200 ms. Before the cure the tail's 5,119 frames (116 ms) were credited too.
     * TA2 (user-observable): a scrobble's listened time is the track's, never the room's ring-out after it.
     * TA3 (semantics): B5 (a) mid-track credit = frames produced, (b) tail chunks past a known target credit 0.
     */
    @Test
    fun `a known end credits the content and not the room's decay`() {
        val room = ConvolverProcessor(44100, 2, 1024, SparseRoomOps.ir(4_096), SparseRoomOps())
        val credits = runToEnd(session(ended(8_820), 8_820L, room))
        val cs = chunks(credits)
        assertEquals("content + the whole tail played", 13_939L, credits.last().emittedAfter)
        val before = cs.filter { it.first < 8_820L }
        val after = cs.filter { it.first >= 8_820L }
        assertTrue("the chunk is 441 frames, so each content credit is exactly 10 ms: ${before.map { it.second }.toSet()}", before.all { it.second == 441L })
        assertTrue("no chunk straddles the target", before.all { it.first + it.second <= 8_820L })
        assertTrue("every content chunk is credited its frames", before.all { it.third == 10L })
        assertEquals("the content is credited whole", 200L, before.sumOf { it.third })
        assertTrue("the decay was played in chunks", after.isNotEmpty())
        assertEquals("the decay chunks hold the whole tail", 5_119L, after.sumOf { it.second })
        assertTrue("every decay chunk is credited 0: ${after.map { it.third }}", after.all { it.third == 0L })
        room.destroy()
    }

    /**
     * TA1 (what tested): the same stream with target 0 (an UNKNOWN duration): every chunk is credited its frames, the decay included: the last framesEmitted is
     *   13,939, every credit is frames x 1,000 / 44,100 (integer, per chunk), and the decay's chunks carry a nonzero total credit.
     * TA2 (user-observable): a stream whose length is unknown counts what plays, as before the cure.
     * TA3 (semantics): B5 (c) "with target 0, every frame is credited".
     */
    @Test
    fun `an unknown duration credits every frame`() {
        val room = ConvolverProcessor(44100, 2, 1024, SparseRoomOps.ir(4_096), SparseRoomOps())
        val credits = runToEnd(session(ended(8_820), 0L, room))
        val cs = chunks(credits)
        assertEquals(13_939L, credits.last().emittedAfter)
        assertTrue("every chunk is credited its frames", cs.all { it.third == it.second * 1_000L / 44_100L })
        assertTrue("the decay is credited too", cs.filter { it.first >= 8_820L }.sumOf { it.third } > 0L)
        room.destroy()
    }

    /**
     * TA1 (what tested): a GAPLESS JOIN through the real loop: A (4,410 frames, ended) in a SwappablePcmSource with B (4,410 frames) staged, target 4,410 (A's), the
     *   commit callback extending the target by B's 4,410 inside the read. The last framesEmitted is 4,410 + 4,410 + 5,119 = 13,939 (one tail, at B's end). The join
     *   chunk (the one that began at 4,410, the old target) is credited its 441 frames (the target is read fresh after the commit; with the iteration's snapshot it would
     *   have been 0); every chunk that began before 8,820 is credited 10 ms, 200 ms in all; every chunk at or past 8,820 is credited 0.
     * TA2 (user-observable): an album played gaplessly is scrobbled with each track's full listened time; only the room's ring-out after the last track is uncounted.
     * TA3 (semantics): B5 (a) "across a gapless join, the credit equals the frames produced".
     */
    @Test
    fun `a gapless join is credited whole and only the final decay is not`() {
        val room = ConvolverProcessor(44100, 2, 1024, SparseRoomOps.ir(4_096), SparseRoomOps())
        val swap = SwappablePcmSource(ended(4_410))
        lateinit var s: PacedStreamingSession
        assertTrue(swap.prepareSwap(ended(4_410), 4_410L, 0L, { 0L }, onSwapCommitted = { s.extendTargetFrames(it) }))
        s = session(swap, 4_410L, room)
        val credits = runToEnd(s)
        val cs = chunks(credits)
        assertEquals("A + B + one tail", 13_939L, credits.last().emittedAfter)
        val join = cs.first { it.first == 4_410L }
        assertEquals("the join chunk is B's first 441 frames", 441L, join.second)
        assertEquals("and it is credited", 10L, join.third)
        val before = cs.filter { it.first < 8_820L }
        assertTrue(before.all { it.second == 441L && it.third == 10L })
        assertEquals(200L, before.sumOf { it.third })
        val after = cs.filter { it.first >= 8_820L }
        assertEquals(5_119L, after.sumOf { it.second })
        assertTrue(after.all { it.third == 0L })
        room.destroy()
    }

    private fun await(seconds: Long, condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < end && !condition()) Thread.sleep(2)
        return condition()
    }

    /**
     * TA1 (what tested): SEEK SITE 1 in the real loop. Content 2,048 frames (ended) in the session's own float pipeline buffer (so the seek takes
     *   `activeFloatPipelineBuffer?.resetForSeek()`, which skips clearExhaustion), a 131,072-tap room (tail 132,095, about 3 s) and the EQ. Once the loop has armed the
     *   tail (both stages' edges held, observed), `seekTo(0)` is requested. After the seek is consumed (framesEmitted back to 0) both stages' edges are released, and
     *   they stay released while the reset buffer is empty: no read can return frames (the source is drained and not ended), so the release is the seek site's own.
     *   Without the cure the stages would stay held until real frames flowed.
     * TA2 (user-observable): a seek during the room's ring-out frees a pending EQ or room change at once.
     * TA3 (semantics): B3 (site 1, ~:2700) "holdEdges(false) reaches the EQ and the room before any read".
     */
    @Test
    fun `a seek during the armed tail releases the stages before any read returns frames`() {
        val eq = EqProcessor(44100)
        val room = ConvolverProcessor(44100, 2, 1024, SparseRoomOps.ir(131_072), SparseRoomOps())
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 4_096)
        val src = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(2_048 * 2) { 0.25f }, 0, 2_048); buffer.signalEndOfStream()
        val s = session(src, 2_048L, room, eq, buffer)
        val worker = Thread({ s.start() }, "tail-seek-session")
        worker.start()
        try {
            assertTrue("the loop armed the tail", await(10) { SparseRoomOps.edgesHeld(room) && SparseRoomOps.edgesHeld(eq) })
            assertTrue("inside the decay", s.framesEmitted in 2_048L until 2_048L + 132_095L)
            s.seekTo(0L)
            assertTrue("the seek was consumed", await(5) { s.framesEmitted == 0L })
            assertTrue("the stages are released", await(2) { !SparseRoomOps.edgesHeld(room) && !SparseRoomOps.edgesHeld(eq) })
            Thread.sleep(200)
            assertEquals("no read returned frames after the seek", 0L, s.framesEmitted)
            assertFalse("still released", SparseRoomOps.edgesHeld(room) || SparseRoomOps.edgesHeld(eq))
        } finally {
            s.stop(); worker.join(10_000)
            eq.destroy(); room.destroy()
        }
    }
}
