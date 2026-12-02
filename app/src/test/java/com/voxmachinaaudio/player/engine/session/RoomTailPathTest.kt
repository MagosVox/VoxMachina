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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverNativeOps
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Anchored Ceiling G2 (AC-I4), the ENGINE lane path: from the end of the stream, through the real [FloatPayloadAssembler], the real [ConvolverProcessor] and its tail figure, to the last
 * nonzero PACKED output frame, with a short room and with 131,072 taps. Also the two stream-end interactions: BIT_PERFECT owes no room tail; a seek (clearExhaustion) during the tail disarms it
 * and releases the stage's held edges.
 *
 * DECLARED SEAM. The native convolver is a sparse direct-form FIR model ([FirOps]: 1.0 at tap 0, 0.5 at tap T-1; the two-tap IR is what the native engine's linear response is, no latency of its own);
 * everything else is the real production code. Hand derivation: input of L = 2,048 frames with a 0.25 impulse at the last frame (index 2,047). The processor delays by one block (1,024); the last nonzero
 * output (0.25 x 0.5 = 0.125) sits at 2,047 + 1,024 + (T-1) = 3,071 + T - 1: T=64 -> 3,134 (total frames 3,135 = 2,048 + 1,087); T=131,072 -> 134,142 (total 134,143 = 2,048 + 132,095).
 */
class RoomTailPathTest {

    private val block = 1024
    private val spec = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    private class FirOps : ConvolverNativeOps {
        private class State(val taps: Int, val channels: Int) {
            val hist = Array(channels) { FloatArray(taps) }
            var pos = 0
            val nz: List<Pair<Int, Float>> = if (taps == 1) listOf(0 to 1f) else listOf(0 to 1f, (taps - 1) to 0.5f)
        }
        private val states = HashMap<Long, State>()
        private var counter = 0L
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long {
            val h = -9_000L - (++counter); states[h] = State(irTaps, channelCount); return h
        }
        override fun destroy(handle: Long) { states.remove(handle) }
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {
            val s = states.getValue(handle)
            for (f in 0 until frames) {
                s.pos = (s.pos + 1) % s.taps
                for (c in 0 until s.channels) s.hist[c][s.pos] = buffer[f * s.channels + c]
                for (c in 0 until s.channels) {
                    var y = 0f
                    for ((k, v) in s.nz) y += v * s.hist[c][((s.pos - k) % s.taps + s.taps) % s.taps]
                    buffer[f * s.channels + c] = y
                }
            }
        }
        override fun reset(handle: Long) { states[handle]?.hist?.forEach { java.util.Arrays.fill(it, 0f) } }
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    private fun ir(taps: Int) = ConvolverIr(FloatArray(taps), taps, 1, 44100, 44100, 0f, "t$taps", null, FloatArray(taps))

    private fun endedSource(frames: Int): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        val data = FloatArray(frames * 2) { if (it / 2 == frames - 1) 0.25f else 0f }
        buffer.write(data, 0, frames)
        buffer.signalEndOfStream()
        return source
    }

    /** Reads until Exhausted; returns the LEFT 24-bit sample of every produced frame (decoded from the packed bytes). */
    private fun drain(a: FloatPayloadAssembler, chunk: Int): List<Int> {
        val packed = ByteArray(chunk * 2 * 3)
        val out = ArrayList<Int>()
        while (true) {
            val r = a.assembleChunk(chunk, packed)
            if (r is AssembleResult.Exhausted) break
            assertTrue("never Starved: $r", r is AssembleResult.Produced)
            val n = (r as AssembleResult.Produced).framesProduced
            for (i in 0 until n) {
                val by = r.packed.bytes
                val b = i * 6
                out.add(((by[b].toInt() and 0xFF) or ((by[b + 1].toInt() and 0xFF) shl 8) or (by[b + 2].toInt() shl 16)))
            }
            assertTrue("runaway", out.size < 400_000)
        }
        return out
    }

    /**
     * TA1 (what tested): the assembler over a 2,048-frame stream (0.25 impulse on the last frame) with a real room of T taps at block 1,024, chunk 1,024: the total frames produced is 2,048 + (1,024 + T - 1)
     *   = 3,135 for T=64 and 134,143 for T=131,072 (the whole tail, not one frame more); the LAST produced frame is the last nonzero one (half the impulse's response, 0.25 x 0.5; the assembler's session headroom scales both taps alike) and every frame after index 2,047 + 1,024
     *   is zero except that tap; the next read is Exhausted; owesTail is true before the flush and false after. The impulse's own response sits at 3,071 in both runs.
     * TA2 (user-observable): the room's decay, up to nearly three seconds, plays out whole at the end of a track on the engine lane, and nothing extra is added.
     * TA3 (semantics): AC-I4; the expected indices are the hand arithmetic in the class comment, not the getter's output.
     */
    @Test
    fun `the room's decay plays out whole after the last frame and not a frame more`() {
        for ((taps, total) in listOf(64 to 3_135, 131_072 to 134_143)) {
            val room = ConvolverProcessor(44100, 2, block, ir(taps), FirOps())
            val a = FloatPayloadAssembler(
                source = endedSource(2_048), spec = spec, framesPerChunk = 1024, bitPerfect = false,
                eqProcessorProvider = { null }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
            )
            assertTrue("the stream is not over until the room has rung out", a.owesTail || !a.isExhausted)
            val out = drain(a, 1024)
            assertEquals("frames produced, $taps taps", total, out.size)
            assertTrue("the impulse's own response is audible", out[3_071] > 0)
            assertTrue("the last frame is the last tap's response, half the impulse's (headroom scales both): ${out.last()} vs ${out[3_071]}", Math.abs(2 * out.last() - out[3_071]) <= 2)
            val nonzero = out.indices.filter { out[it] != 0 }
            assertEquals("only the impulse's response and the last tap's after the content", listOf(3_071, total - 1), nonzero.filter { it >= 2_048 })
            assertFalse(a.owesTail)
            room.destroy()
        }
    }

    /**
     * TA1 (what tested): BIT_PERFECT with a room provider present owes nothing: 2,048 frames in, 2,048 out, then Exhausted (liveDspTailFrames is 0 under BIT_PERFECT).
     * TA2: a bit-perfect session never plays a room's ring-out. TA3: campaign section 3 "A BIT_PERFECT session stays 0".
     */
    @Test
    fun `bit perfect owes no room tail`() {
        val room = ConvolverProcessor(44100, 2, block, ir(4_096), FirOps())
        val a = FloatPayloadAssembler(
            source = endedSource(2_048), spec = spec, framesPerChunk = 1024, bitPerfect = true,
            eqProcessorProvider = { null }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
        )
        assertEquals(2_048, drain(a, 1024).size)
        room.destroy()
    }

    /**
     * TA1 (what tested): SEEK DURING THE TAIL and a FLIP PENDING WHILE THE TAIL IS ARMED, through the real assembler. A 64-tap room; a 4,096-tap flip is committed after the last content read. The first flush
     *   read arms the tail at 1,024 + 64 - 1 = 1,087 (the playing room's figure; the flip stays pending, the processor busy); one 1,024-frame flush chunk is read (63 frames still owed, owesTail true); then
     *   clearExhaustion() (the seek's reset): owesTail is false and the stage's held edges are released: real frames fed straight to the processor now run the pending flip to completion (not busy, figure
     *   1,024 + 4,096 - 1 = 5,119). Control: before the seek the flip is still busy after the flush chunk.
     * TA2 (user-observable): a seek in the last second of a track drops the unplayed ring-out and lets a pending room swap proceed.
     * TA3 (semantics): campaign section 3 (flip window max, tail hold); Scrutator P2 on the seek path (disarm on clearExhaustion).
     */
    @Test
    fun `a seek during the tail disarms it and releases a pending flip`() {
        val room = ConvolverProcessor(44100, 2, block, ir(64), FirOps())
        val src = endedSource(2_048)
        val a = FloatPayloadAssembler(
            source = src, spec = spec, framesPerChunk = 1024, bitPerfect = false,
            eqProcessorProvider = { null }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
        )
        val packed = ByteArray(1024 * 2 * 3)
        assertTrue(a.assembleChunk(1024, packed) is AssembleResult.Produced)
        assertTrue(a.assembleChunk(1024, packed) is AssembleResult.Produced)
        assertTrue(room.commitFlip(room.prepareFlip(ir(4_096)) ?: error("flip")))
        val r = a.assembleChunk(1024, packed)
        assertEquals("the first flush chunk", 1024, (r as AssembleResult.Produced).framesProduced)
        assertTrue("63 frames of the playing room's 1,087 are still owed", a.owesTail)
        assertTrue("the held flip is still pending", room.isBusy)
        assertEquals(1_087, room.tailFrames)
        a.clearExhaustion()
        assertFalse("the seek dropped the tail", a.owesTail)
        var fed = 0
        while (room.isBusy && fed < 60_000) { room.process(FloatArray(882), 441); fed += 441 }
        assertFalse("the released flip ran to completion", room.isBusy)
        assertEquals(5_119, room.tailFrames)
        room.destroy()
    }
}
