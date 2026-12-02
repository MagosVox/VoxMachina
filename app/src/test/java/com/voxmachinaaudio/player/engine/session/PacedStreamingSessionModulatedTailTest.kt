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

import com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader
import com.voxmachinaaudio.player.audio.dsd.ScriptedModulatorUnit
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.dsd.modulationTag
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * Rite of the Shaped Bit, Gate 2-B (coda to the fixup) - the modulated session's END OF STREAM through
 * the REAL exit predicate of the pacing loop (`framesEmitted >= currentTargetFrames && assembler.isExhausted`).
 * The REAL [PacedStreamingSession.start] runs on a worker thread, in the DSD_MODULATED domain, over a real
 * [ModulatingDsdByteReader] and a real [BufferedDsdByteSourcePipeline] (scripted decoder and unit), a
 * recording INLINE sink and the scripted verified-rate connection of [ModulatedSessionRig]. DECLARED
 * seams: the Robolectric sdk-33 runner, the scripted connection, the recording sink (a `NativeUsbByteSink`
 * is JNI), the scripted decoder and unit. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ScriptedUsbDeviceConnectionShadow::class])
class PacedStreamingSessionModulatedTailTest {

    /**
     * TA1 (what tested): A 300-frame stereo decoder behind a unit that ends with a 6-byte flush tail
     *   modulates to 2 400 + 6 = 2 406 DSD bytes per channel (2 406 mod 4 = 2, hand-figured), the whole ring
     *   filled and ended BEFORE the session starts. The session's target is the source-derived 600 packed
     *   frames (300 x 88 200 / 44 100), so the loop's `framesEmitted >= target` is already true while 6
     *   bytes per channel remain: the last ring read returns 6 bytes (one whole frame, a 2-byte carry)
     *   and the source is drained at the very next exit check. The wire (every write after the all-idle
     *   pre-roll) is exactly 602 frames = 4 816 bytes: frames 0..600 carry the unit's tags for per-channel
     *   bytes 0..2 403, and frame 601 carries each channel's last two bytes (tags 2 404 and 2 405) then
     *   two DSD idle bytes (0x69), emitted once. Before the cure the loop left at that exit check with the
     *   carry unflushed and the wire ended at 601 frames.
     * TA2 (user-observable): The last bytes the modulator produced for a track reach the DAC at the end
     *   of the track - the loop does not end the session one step before the final padded frame (no
     *   truncated tail, no discontinuity at the track's end), and the tail is not played twice.
     * TA3 (semantics): The carrying assembler's end-of-stream law (`DsdNativePayloadAssembler`,
     *   `carryUnalignedTail`: a final partial subslot is completed with the DSD idle byte) as seen by
     *   `PacedStreamingSession`'s EXIT CHECK (SC10), which reads `assembler.isExhausted`; and the
     *   byte-integrity stance of the modulated family (`charter.md`: no byte lost at a seam). The wire
     *   layout is the pre-existing native one; the test claims bytes and order only.
     */
    @Test
    fun `the exit check leaves a carried tail to the flush - every byte reaches the wire once`() {
        val decoder = ScriptedPcmSource(totalFrames = 300L)
        val reader = ModulatingDsdByteReader(
            decoder = decoder, target = DsdRate.DSD64, feed = decoder,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2, tailBytes = 6) },
        )
        val pipeline = BufferedDsdByteSourcePipeline.wrap(reader, reader.channelCount, reader.dsdRateHz, DsdRate.DSD64)
        assertTrue("the first fill must land", pipeline.startAndAwaitFill(10, TimeUnit.SECONDS))
        val ended = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < ended && !pipeline.buffer.isEndOfStream) Thread.sleep(2)
        assertTrue("the whole stream must be in the ring before the session starts", pipeline.buffer.isEndOfStream)

        val (device, connection) = ModulatedSessionRig.deviceAndConnection(ModulatedSessionRig.DSD64_FRAME_RATE_HZ)
        val sink = ModulatedSessionRig.RecordingSink()
        val session = PacedStreamingSession(
            device = device, connection = connection, profile = ModulatedSessionRig.dsdProfile(),
            spec = ModulatedSessionRig.dsdSpec(), sink = sink, targetFrames = 600L,
            wakeLock = null, postSetCurDelayOverrideMs = 0L,
            pipelineDomain = PipelineDomain.DSD_MODULATED, dsdByteSource = pipeline.source,
        )
        val worker = Thread({ session.start() }, "modulated-tail-session")
        worker.start()
        try {
            worker.join(20_000)
            assertTrue("the session must run to the end of the track", !worker.isAlive)
        } finally {
            session.stop()
            worker.join(10_000)
            pipeline.stopAndJoin()
        }

        val idle = 0x69.toByte()
        val data = sink.recordedWrites().dropWhile { w -> w.all { it == idle } }
        val wire = data.fold(ByteArray(0)) { acc, w -> acc + w }
        assertEquals("602 frames of 8 bytes (601 whole + the padded tail), the tail once", 4_816, wire.size)
        for (f in 0 until 601) for (ch in 0 until 2) for (b in 0 until 4) {
            assertEquals("frame $f ch $ch byte $b", modulationTag(ch, f * 4 + b), wire[f * 8 + ch * 4 + b])
        }
        for (ch in 0 until 2) {
            assertEquals("tail byte 0 ch $ch", modulationTag(ch, 2_404), wire[601 * 8 + ch * 4 + 0])
            assertEquals("tail byte 1 ch $ch", modulationTag(ch, 2_405), wire[601 * 8 + ch * 4 + 1])
            assertEquals("idle pad 0 ch $ch", idle, wire[601 * 8 + ch * 4 + 2])
            assertEquals("idle pad 1 ch $ch", idle, wire[601 * 8 + ch * 4 + 3])
        }
    }
}
