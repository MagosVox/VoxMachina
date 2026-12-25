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
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverNativeOps
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.EqNativeOps
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Anchored Ceiling cure round (the Errant's P2-1), the ENGINE lane path with the graphic EQ ENGAGED: from the end of the stream, through the real
 * [FloatPayloadAssembler], the real [EqProcessor] and the real [ConvolverProcessor] in series, to the last nonzero PACKED output frame. The summed chain tail
 * (EQ block + EQ taps - 1, then the room's block + taps - 1) is written whole, and not a frame more. The mirror of [RoomTailPathTest].
 *
 * DECLARED SEAMS. (1) The native EQ is [EqFirOps]: a graphic state is a delay of one native block B (the pre-rolled output ring) followed by a sparse direct-form
 * FIR of T taps (1.0 at tap 0, 0.5 at tap T-1); that this is where the REAL native EQ's last nonzero output lands (block + taps - 1) is MEASURED by the host gtest
 * AnchoredCeiling.TheGraphicEqsLastNonzeroOutputLandsBlockPlusTapsMinusOneAfterTheLastInput. (2) The native room is [RoomFirOps], RoomTailPathTest's model (1.0 at tap 0,
 * 0.5 at tap T-1; the processor's own rebuffering supplies its one block of 1,024). What runs for real: the assembler's arming (liveDspTailFrames sums the stages' own
 * figures), the countdown, the chunked flush, the chain order and the packer.
 *
 * Hand derivation: L = 2,048 frames, a 0.25 impulse on the last (index 2,047). The EQ emits 0.25 at 2,047 + B and 0.125 at 2,047 + B + T - 1; the room delays each by 1,024 and
 * echoes it at +Tr - 1 at half weight. The last nonzero output (0.25 x 0.5 x 0.5 = 0.0625) sits at 2,047 + (B + T - 1) + (1,024 + Tr - 1).
 *   (a) B = 256, T = 4,096, Tr = 64: EQ figure 4,351, room 1,087; total frames 2,048 + 4,351 + 1,087 = 7,486; nonzero after the content at 3,327 (0.25), 3,390 (0.125), 7,422 (0.125), 7,485 (0.0625).
 *   (b) B = 1,024, T = 65,536, Tr = 131,072: EQ 66,559, room 132,095; total 2,048 + 66,559 + 132,095 = 200,702; nonzero at 4,095, 135,166, 69,630, 200,701.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class EqRoomTailPathTest {

    private val spec = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    /** A sparse direct-form FIR over [taps] frames of per-channel history (two nonzero taps: 1.0 at 0 and 0.5 at taps - 1). */
    internal class SparseFir(val taps: Int, val channels: Int) {
        val hist = Array(channels) { FloatArray(taps) }
        var pos = 0
        fun run(buffer: FloatArray, frames: Int) {
            for (f in 0 until frames) {
                pos = (pos + 1) % taps
                for (c in 0 until channels) hist[c][pos] = buffer[f * channels + c]
                for (c in 0 until channels) buffer[f * channels + c] = hist[c][pos] + 0.5f * hist[c][(pos + 1) % taps]
            }
        }
    }

    /** The graphic EQ model: one native block of pre-rolled delay, then the sparse FIR; parametric is a pass-through. */
    internal class EqFirOps(val block: Int, val taps: Int) : EqNativeOps {
        inner class State { var live = false; val q = ArrayDeque<Float>(); val fir = SparseFir(taps, 2) }
        val states = HashMap<Long, State>()
        private var counter = 0L
        override fun create(maxBands: Int, channelCount: Int, sampleRateHz: Int): Long = (-700L - (++counter)).also { states[it] = State() }
        override fun destroy(handle: Long) { states.remove(handle) }
        override fun configure(handle: Long, frequencies: FloatArray, gainsDb: FloatArray, qValues: FloatArray, filterTypes: IntArray, enabled: BooleanArray, bandCount: Int, preampDb: Float, headroomDb: Float, mode: Int) {
            val s = states.getValue(handle)
            s.live = mode == EqMode.GRAPHIC.ordinal && bandCount > 0 && gainsDb.any { it != 0f }
            s.q.clear()
            if (s.live) repeat(block * 2) { s.q.add(0f) }
        }
        override fun process(handle: Long, buffer: FloatArray, sampleCount: Int) {
            val s = states.getValue(handle)
            if (!s.live) return
            for (i in 0 until sampleCount) { s.q.add(buffer[i]); buffer[i] = s.q.removeFirst() }
            s.fir.run(buffer, sampleCount / 2)
        }
        override fun resetState(handle: Long) {}
        override fun isFlat(handle: Long) = false
        override fun peakGainDb(handle: Long) = 0f
        override fun tailFrames(handle: Long) = if (states[handle]?.live == true) block else 0
        override fun firTaps(handle: Long) = taps
        override fun prepareGraphicPlan(rate: Int, channels: Int, freqs: FloatArray, gains: FloatArray, qs: FloatArray, types: IntArray, enabled: BooleanArray, count: Int, preampDb: Float, headroomDb: Float): Long = 0L
        override fun planPeakGainDb(plan: Long) = 0f
        override fun freePlan(plan: Long) {}
        override fun commitGraphicPlan(handle: Long, plan: Long, outOld: LongArray): Int = 1
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int = 0
    }

    internal class RoomFirOps : ConvolverNativeOps {
        private val states = HashMap<Long, SparseFir>()
        private var counter = 0L
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long =
            (-9_500L - (++counter)).also { states[it] = SparseFir(irTaps, channelCount) }
        override fun destroy(handle: Long) { states.remove(handle) }
        override fun process(handle: Long, buffer: FloatArray, frames: Int) = states.getValue(handle).run(buffer, frames)
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    private fun ir(taps: Int) = ConvolverIr(FloatArray(taps), taps, 1, 44100, 44100, 0f, "t$taps", null, FloatArray(taps))

    private fun endedSource(frames: Int): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(frames * 2) { if (it / 2 == frames - 1) 0.25f else 0f }, 0, frames)
        buffer.signalEndOfStream()
        return source
    }

    /** Reads until Exhausted; returns the LEFT 24-bit sample of every produced frame. */
    private fun drain(a: FloatPayloadAssembler, chunk: Int): List<Int> {
        val packed = ByteArray(chunk * 2 * 3)
        val out = ArrayList<Int>()
        while (true) {
            val r = a.assembleChunk(chunk, packed)
            if (r is AssembleResult.Exhausted) break
            assertTrue("never Starved: $r", r is AssembleResult.Produced)
            val n = (r as AssembleResult.Produced).framesProduced
            val by = r.packed.bytes
            for (i in 0 until n) {
                val b = i * 6
                out.add(((by[b].toInt() and 0xFF) or ((by[b + 1].toInt() and 0xFF) shl 8) or (by[b + 2].toInt() shl 16)))
            }
            assertTrue("runaway", out.size < 400_000)
        }
        return out
    }

    /**
     * TA1 (what tested): the assembler over a 2,048-frame stream (0.25 impulse on the last frame), chunk 1,024, with a graphic EQ (block B, T taps) and a room (Tr taps) in
     *   series. The stages report their own figures (B + T - 1 and 1,024 + Tr - 1, hand: 4,351 / 1,087 and 66,559 / 132,095); the total frames produced equal 2,048 plus their
     *   sum (7,486 and 200,702), the LAST produced frame is the last nonzero one (the impulse through the EQ's last tap and the room's last tap: a quarter of the impulse's
     *   first image), the only nonzero frames after the content are the four hand-derived images, owesTail is false at the end, and the next read is Exhausted.
     *   Control: the same stream with the EQ in PARAMETRIC mode (figure 0) writes 2,048 + the room's figure only, 3,135.
     * TA2 (user-observable): with the graphic EQ and a room engaged, the end of a track plays the EQ's ring-out and the room's decay whole, and nothing extra.
     * TA3 (semantics): the cure's contract (the summed chain tail is written whole at the end of a stream); AC-I4; the content cut-off law. Expected indices are the
     *   class comment's hand arithmetic, never read from the getters.
     */
    @Test
    fun `the EQ and room tails in series play out whole after the last frame and not a frame more`() {
        data class Case(val b: Int, val t: Int, val tr: Int, val eqFig: Int, val roomFig: Int, val total: Int, val images: List<Int>)
        for (c in listOf(
            Case(256, 4_096, 64, 4_351, 1_087, 7_486, listOf(3_327, 3_390, 7_422, 7_485)),
            Case(1_024, 65_536, 131_072, 66_559, 132_095, 200_702, listOf(4_095, 69_630, 135_166, 200_701)),
        )) {
            val eq = EqProcessor(44100, EqFirOps(c.b, c.t))
            eq.configure(listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK)), 0f, 0f, EqMode.GRAPHIC)
            val room = ConvolverProcessor(44100, 2, 1024, ir(c.tr), RoomFirOps())
            assertEquals("EQ figure", c.eqFig, eq.tailFrames)
            assertEquals("room figure", c.roomFig, room.tailFrames)
            val a = FloatPayloadAssembler(
                source = endedSource(2_048), spec = spec, framesPerChunk = 1024, bitPerfect = false,
                eqProcessorProvider = { eq }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
            )
            val out = drain(a, 1024)
            assertEquals("frames produced (B=${c.b}, T=${c.t}, Tr=${c.tr})", c.total, out.size)
            val nonzero = out.indices.filter { out[it] != 0 && it >= 2_048 }
            assertEquals("only the four images after the content", c.images.sorted(), nonzero)
            assertEquals("the last frame is the last nonzero", c.total - 1, nonzero.last())
            val first = out[c.images.min()]
            assertTrue("the first image is audible", first > 0)
            assertTrue("the last frame is a quarter of the first image: ${out.last()} vs $first", Math.abs(4 * out.last() - first) <= 4)
            assertFalse(a.owesTail)
            room.destroy()
            eq.destroy()
        }
        val eq = EqProcessor(44100, EqFirOps(256, 4_096))
        eq.configure(listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK)), 0f, 0f, EqMode.PARAMETRIC)
        val room = ConvolverProcessor(44100, 2, 1024, ir(64), RoomFirOps())
        val a = FloatPayloadAssembler(
            source = endedSource(2_048), spec = spec, framesPerChunk = 1024, bitPerfect = false,
            eqProcessorProvider = { eq }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
        )
        assertEquals("a parametric EQ adds no tail", 3_135, drain(a, 1024).size)
        room.destroy()
        eq.destroy()
    }

    /**
     * TA1: the assembler with a passage host, a graphic EQ (block 256) and a room whose peak is at frame 300; asserts
     *   the host's chain delay and busy flag after a chunk, again while the room fades to dry, once it has retired,
     *   and with the EQ parametric.
     * TA2: the beat match accounts for the delay of whatever processing is on, and waits while it changes.
     * TA3: local contract: delay = EQ block + room block + peak; a retired or delay-free stage adds 0.
     */
    @Test
    fun `the host is told the chain's delay and whether a stage is changing`() {
        val peaked = ConvolverIr(FloatArray(512).also { it[300] = 1f }, 512, 1, 44100, 44100, 0f, "peaked", null, FloatArray(512))
        val eq = EqProcessor(44100, EqFirOps(256, 4_096))
        eq.configure(listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK)), 0f, 0f, EqMode.GRAPHIC)
        val room = ConvolverProcessor(44100, 2, 1024, peaked, RoomFirOps())
        val a = FloatPayloadAssembler(
            source = endedSource(100_000), spec = spec, framesPerChunk = 1024, bitPerfect = false,
            eqProcessorProvider = { eq }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
        )
        val host = PassageHost(2, 1024, 44100)
        a.passageHost = host
        val packed = ByteArray(1024 * 2 * 3)
        a.assembleChunk(1024, packed)
        assertEquals(256 + 1024 + 300, host.chainDelayFrames)
        assertFalse(host.chainBusy)
        assertTrue(room.beginFadeOut())
        a.assembleChunk(1024, packed)
        assertTrue(host.chainBusy)
        var chunks = 0
        while (!room.isRetireDue && chunks++ < 60) a.assembleChunk(1024, packed)
        a.assembleChunk(1024, packed)
        assertEquals("a retired room adds nothing", 256, host.chainDelayFrames)
        eq.configure(listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK)), 0f, 0f, EqMode.PARAMETRIC)
        a.assembleChunk(1024, packed)
        assertEquals(0, host.chainDelayFrames)
        room.destroy()
        eq.destroy()
    }

    /**
     * TA1: the assembler with a passage host and a graphic EQ (block 256, 1,024 taps), a plan latched on the outgoing
     *   track, which is read to its end before the next one is staged, so the EQ's ring-out enters the hold; asserts
     *   that the arm drops the plan and mixes unmatched over the h held frames (span h, no stretch), and that the
     *   frames written are both tracks, both ring-outs, less h.
     * TA2: a next track that is ready too late still crossfades the ordinary way, and nothing of either track is lost.
     * TA3: local contract: the assembler reports its ring-out to the host, and ring-out in the hold voids the plan.
     */
    @Test
    fun `ring-out in the hold turns a planned crossfade into the unmatched one`() {
        val outgoing = 100_000
        val incoming = 60_000
        val eq = EqProcessor(44100, EqFirOps(256, 1_024))
        eq.configure(listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK)), 0f, 0f, EqMode.GRAPHIC)
        val tail = eq.tailFrames
        assertEquals(256 + 1_024 - 1, tail)
        val source = SwappablePcmSource(endedSource(outgoing))
        val a = FloatPayloadAssembler(
            source = source, spec = spec, framesPerChunk = 1024, bitPerfect = false,
            eqProcessorProvider = { eq }, ledger = IntegrityLedger(16),
        )
        val host = PassageHost(2, 1024, 44100)
        a.passageHost = host
        val packed = ByteArray(1024 * 2 * 3)
        var written = 0
        fun read(): AssembleResult = a.assembleChunk(1024, packed).also {
            if (it is AssembleResult.Produced) written += it.framesProduced
        }
        read()
        val config = PassageSeam.configFor(44_100L, 44100, seconds = 1).copy(beats = beatsOf(0.5, 0.0, 0.525, 0.0))
        assertTrue(host.engage(config, 1_000_000 * 6, 6, (outgoing - written).toLong()))
        val h = host.plannedStretch!!.heldFrames

        var guard = 0
        while (read() !is AssembleResult.Exhausted && guard++ < 1_000) Unit
        assertFalse("the ring-out voids the plan", host.planHolds())
        assertEquals(h, host.heldFrames)

        var span = -1
        var stretched = true
        source.prepareSwap(endedSource(incoming), incoming.toLong(), 0L, { 0L }, {
            span = host.armMix(1f, 1f)
            stretched = host.plannedStretch != null
        })
        while (read() !is AssembleResult.Exhausted && guard++ < 2_000) Unit

        assertEquals(h, span)
        assertFalse(stretched)
        assertEquals(outgoing + tail + incoming + tail - h, written)
        eq.destroy()
    }
}
