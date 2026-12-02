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
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverNativeOps
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The room's sparse direct-form FIR model (RoomTailPathTest's FirOps: 1.0 at tap 0, 0.5 at tap T-1, no latency of its own; the processor's rebuffering supplies its
 * one block). Shared by the Rite of the Anchored Ceiling close tests in this package. DECLARED SEAM: the native convolver has no JVM build.
 */
internal class SparseRoomOps : ConvolverNativeOps {
    private class State(val taps: Int, val channels: Int) {
        val hist = Array(channels) { FloatArray(taps) }
        var pos = 0
        val nz: List<Pair<Int, Float>> = if (taps == 1) listOf(0 to 1f) else listOf(0 to 1f, (taps - 1) to 0.5f)
    }
    private val states = HashMap<Long, State>()
    private var counter = 0L
    override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long {
        val h = -19_000L - (++counter); states[h] = State(irTaps, channelCount); return h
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

    companion object {
        fun ir(taps: Int, rate: Int = 44_100) = ConvolverIr(FloatArray(taps), taps, 1, rate, rate, 0f, "t$taps", null, FloatArray(taps))

        /** The stage's private hold flag (set by holdEdges), read by reflection: the flag the edge adoption consults. */
        fun edgesHeld(stage: Any): Boolean = stage.javaClass.getDeclaredField("tailArmed").also { it.isAccessible = true }.getBoolean(stage)
    }
}

/**
 * Rite of the Anchored Ceiling, campaign close (the section 17 docket "no new pin that a gapless join is unchanged"): a STAGED gapless join is unchanged by the
 * end-of-stream tail, through the REAL [FloatPayloadAssembler], the REAL [SwappablePcmSource] (its drain-swap commit inside the read) and the REAL
 * [ConvolverProcessor] over [SparseRoomOps]. A swap-pending source never arms the tail (its isExhausted is false while a swap is staged, and the commit read
 * returns the next track's frames); real frames disarm an armed tail.
 *
 * Hand figures: room 64 taps at block 1,024: tail 1,024 + 64 - 1 = 1,087. A = 2,048 frames, B = 3,000 frames, chunk 1,024.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class TailGaplessJoinTest {

    private val spec = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    private fun ended(frames: Int): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(frames * 2) { 0.25f }, 0, frames)
        buffer.signalEndOfStream()
        return source
    }

    private fun assembler(src: SwappablePcmSource, room: ConvolverProcessor) = FloatPayloadAssembler(
        source = src, spec = spec, framesPerChunk = 1024, bitPerfect = false,
        eqProcessorProvider = { null }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
    )

    /** One read; returns the frames produced (0 for Exhausted). */
    private fun read(a: FloatPayloadAssembler): Int {
        val r = a.assembleChunk(1024, ByteArray(1024 * 2 * 3))
        if (r is AssembleResult.Exhausted) return 0
        assertTrue("never Starved here: $r", r is AssembleResult.Produced)
        return (r as AssembleResult.Produced).framesProduced
    }

    /**
     * TA1 (what tested): a join STAGED BEFORE A ends (prepareSwap of B, 3,000 frames, while A's 2,048 are unread). Read to Exhausted, sampling after every read the
     *   room's held-edge flag and owesTail: the commit fires once with 3,000; the total is A + B + ONE tail = 2,048 + 3,000 + 1,087 = 6,135; the flag is first set on
     *   the read that follows the 5,048th content frame (no tail is armed at the join: zero frames are never inserted between A and B), it is set exactly once
     *   (never set, cleared and set again), and owesTail is false after every read that leaves content unread (the join at 2,048 included).
     * TA2 (user-observable): a gapless album with the room on plays track to track with no gap: the room's decay plays once, after the last track.
     * TA3 (semantics): section 15 P1-4 ("a staged gapless join is unchanged", `SwappablePcmSource.isExhausted` false while a swap is staged); D1 at the end of the stream only.
     */
    @Test
    fun `a staged join arms no tail between the tracks and plays one tail at the end`() {
        val room = ConvolverProcessor(44100, 2, 1024, SparseRoomOps.ir(64), SparseRoomOps())
        val swap = SwappablePcmSource(ended(2_048))
        val commits = ArrayList<Long>()
        assertTrue(swap.prepareSwap(ended(3_000), 3_000L, 0L, { 0L }, onSwapCommitted = { commits += it }))
        val a = assembler(swap, room)
        var total = 0
        var armedAt = -1
        var armings = 0
        var wasHeld = false
        var guard = 0
        while (guard++ < 100) {
            val before = total
            val n = read(a)
            if (n == 0) break
            total += n
            val held = SparseRoomOps.edgesHeld(room)
            if (held && !wasHeld) { armings++; if (armedAt < 0) armedAt = before }
            wasHeld = held
            // Strictly before B's last content frame (at 5,048 the source is exhausted and the unarmed branch rightly reads the tail owed).
            if (total < 5_048) assertFalse("nothing owed while content flows, the join included (at $total)", a.owesTail)
        }
        assertEquals("the commit fired once, with B's duration", listOf(3_000L), commits)
        assertEquals("A + B + one tail", 6_135, total)
        assertEquals("the tail was armed after the last content frame of B, not at the join", 5_048, armedAt)
        assertEquals("armed exactly once", 1, armings)
        assertFalse(a.owesTail)
        room.destroy()
    }

    /**
     * TA1 (what tested): a join staged AFTER A's tail is armed (a late prewarm). A's 2,048 frames are read with nothing staged; the next read arms the tail (1,087) and
     *   flushes 1,024 (63 owed, owesTail true, the room's edges held); B (3,000) is then staged. The next read commits B and returns REAL frames: the armed tail is void
     *   (owesTail false, the room's edges released) - A's remaining 63 tail frames are not fed as zeros, B's frames run through the same room state in their place. B's end
     *   then arms a FRESH whole tail: the total is 2,048 + 1,024 + 3,000 + 1,087 = 7,159, and Exhausted follows.
     * TA2 (user-observable): a next track that arrives while the room is ringing out starts at once; its own end still plays the room's whole decay.
     * TA3 (semantics): FloatPayloadAssembler "Real program audio flowed: any armed tail is void" (disarmTail on real frames); the countdown re-arms per end of stream.
     */
    @Test
    fun `real frames after an armed tail disarm it and the next end arms a whole tail`() {
        val room = ConvolverProcessor(44100, 2, 1024, SparseRoomOps.ir(64), SparseRoomOps())
        val swap = SwappablePcmSource(ended(2_048))
        val a = assembler(swap, room)
        assertEquals(1_024, read(a)); assertEquals(1_024, read(a))
        assertEquals("the first flush chunk", 1_024, read(a))
        assertTrue("63 of 1,087 still owed", a.owesTail)
        assertTrue("the edges are held while the tail is armed", SparseRoomOps.edgesHeld(room))
        assertTrue(swap.prepareSwap(ended(3_000), 3_000L, 0L, { 0L }))
        assertEquals("the commit read returns B's real frames", 1_024, read(a))
        assertFalse("real frames voided the armed tail", a.owesTail)
        assertFalse("and released the edges", SparseRoomOps.edgesHeld(room))
        var total = 2_048 + 1_024 + 1_024
        var guard = 0
        while (guard++ < 100) { val n = read(a); if (n == 0) break; total += n }
        assertEquals("B's end owes a fresh whole tail", 7_159, total)
        assertFalse(a.owesTail)
        room.destroy()
    }
}
