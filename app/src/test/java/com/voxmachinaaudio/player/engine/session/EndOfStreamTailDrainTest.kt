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
import com.voxmachinaaudio.player.heretical.session.HereticalDspChainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Equal Depth, G2 audit: the END-OF-STREAM TAIL DRAIN of the two float chains (FloatPayloadAssembler and the
 * heretical HereticalDspChainSource) and the exit predicate of the pacing loop.
 *
 * A graphic EQ and the room convolver each hold their last block of program audio and their FIR's ring-out (block + taps - 1 frames each) until
 * zeros are fed through them. After the source ends, each chain feeds zeros for exactly the delay its stages report, and only then
 * reports Exhausted; the pacing loop must not leave while the assembler [PayloadAssembler.owesTail].
 *
 * DECLARED SEAMS. The JVM has no native library, so a live EqProcessor / ConvolverProcessor reports tailFrames == 0 here and a
 * stage that really holds a tail cannot be constructed. The tail count is therefore ARMED through reflection on the private
 * countdown (`tailRemaining`), after the real program frames have flowed: the countdown, the flush, the chunking, the ordering
 * against Exhausted and the exit predicate are the real code; the native stage delay that fills the armed value is proven where
 * the JVM cannot reach: host gtest EqualDepthGoldens.GraphicTailFlushEmitsTheLastProgramFrames and EqGetTailFramesReportsTheLiveBlock.
 */
class EndOfStreamTailDrainTest {

    private val spec = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    private fun endedSource(frames: Int): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(frames * 2) { 0.25f }, 0, frames)
        buffer.signalEndOfStream()
        return source
    }

    private fun arm(target: Any, frames: Int) {
        val f = target.javaClass.getDeclaredField("tailRemaining")
        f.isAccessible = true
        f.setInt(target, frames)
    }

    /**
     * TA1 (what tested): a FloatPayloadAssembler over a 100-frame source that has signalled its end, 64 frames per chunk, BIT_PERFECT off, no stage: two reads
     *   return the 100 program frames (64 + 36), then the tail countdown is armed to 300 (reflection; see the class comment) and the assembler is read until it
     *   answers Exhausted. Asserts: before the flush `owesTail` is true; the flush produces chunks (Produced, never Exhausted, never Starved) totalling EXACTLY 300
     *   frames, each at most 64; `owesTail` stays true until the last of them and is false after; the next read is Exhausted; total produced frames are 100 + 300.
     * TA2 (user-observable): the last block of a track (the one the EQ and the room correction hold back) reaches the DAC before the track is declared over: nothing is cut
     *   off the end, and no silence is added beyond the delay the chain really holds.
     * TA3 (semantics): campaign 13.20/G2 audit (end-of-stream tail drain: zero-feed for exactly the stages' reported delay, Exhausted only after) and the PayloadAssembler.owesTail contract.
     */
    @Test
    fun `float assembler flushes exactly the armed tail after the last program frame and only then answers Exhausted`() {
        val assembler = FloatPayloadAssembler(
            source = endedSource(100), spec = spec, framesPerChunk = 64, bitPerfect = false,
            eqProcessorProvider = { null }, ledger = IntegrityLedger(16),
        )
        val packed = ByteArray(64 * 2 * 3)
        var program = 0
        for (i in 0 until 2) {
            val r = assembler.assembleChunk(64, packed)
            assertTrue("program read $i must be Produced, got $r", r is AssembleResult.Produced)
            program += (r as AssembleResult.Produced).framesProduced
        }
        assertEquals("the 100 program frames", 100, program)
        arm(assembler, 300)
        assertTrue("the armed tail is owed", assembler.owesTail)
        var flushed = 0
        var chunks = 0
        while (true) {
            val r = assembler.assembleChunk(64, packed)
            if (r is AssembleResult.Exhausted) break
            assertTrue("a flush chunk must be Produced, got $r", r is AssembleResult.Produced)
            val n = (r as AssembleResult.Produced).framesProduced
            assertTrue("a flush chunk is at most one chunk: $n", n in 1..64)
            flushed += n
            chunks++
            assertTrue("runaway flush", chunks < 20)
            assertEquals("owesTail must stay true until the whole tail is out", flushed < 300, assembler.owesTail)
        }
        assertEquals("exactly the armed tail is flushed, nothing truncated, nothing extra", 300, flushed)
        assertFalse(assembler.owesTail)
        assertEquals(100 + 300, program + flushed)
    }

    /**
     * TA1 (what tested): the same assembler with no stage delay (tail 0, the unarmed default on the JVM, where every stage reports 0): after the last program frame the next read is
     *   Exhausted at once and owesTail is false. Also the BIT_PERFECT arm with a tail armed by hand is not the point here: the unarmed path is.
     * TA2 (user-observable): a plain chain (no graphic EQ, no room convolver) ends the track at its last frame as it always did; the cure adds nothing to it.
     * TA3 (semantics): no regression of the Law A3 end-of-stream (Exhausted when the source is drained and EOS) for chains with no delay.
     */
    @Test
    fun `float assembler with no stage delay answers Exhausted at once after the last frame`() {
        val assembler = FloatPayloadAssembler(
            source = endedSource(64), spec = spec, framesPerChunk = 64, bitPerfect = false,
            eqProcessorProvider = { null }, ledger = IntegrityLedger(16),
        )
        val packed = ByteArray(64 * 2 * 3)
        assertTrue(assembler.assembleChunk(64, packed) is AssembleResult.Produced)
        assertFalse("nothing owed when no stage holds a tail", assembler.owesTail)
        assertTrue(assembler.assembleChunk(64, packed) is AssembleResult.Exhausted)
    }

    /** A fixed-length source that ends. */
    private class EndingSource(private var frames: Int, override val channelCount: Int = 2) : com.voxmachinaaudio.player.heretical.source.PcmFloatSource {
        override val sampleRateHz: Int = 44100
        override val sourceBitDepth: Int = 32
        override val isExhausted: Boolean get() = frames == 0
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(frames, requestedFrames)
            java.util.Arrays.fill(target, 0, n * channelCount, 0.25f)
            frames -= n
            return n
        }
        override fun close() {}
    }

    /**
     * TA1 (what tested): the heretical HereticalDspChainSource over a 100-frame source and no stage: the 100 program frames are returned (64 + 36); the tail is armed to 300 (reflection);
     *   `isExhausted` stays false while any tail frame remains, the flush reads return 64, 64, 64, 64, 44 frames of zeros-through-the-chain (the program tail), and only after the 300th does
     *   `isExhausted` become true and the next read return 0.
     * TA2 (user-observable): on the Bluetooth / heretical path the same guarantee: the last block of the track emerges before the stream is declared finished.
     * TA3 (semantics): campaign G2 audit (tail drain on the heretical chain) and the PcmFloatSource contract (isExhausted && read == 0 means stop).
     */
    @Test
    fun `heretical chain source stays not exhausted until its armed tail is flushed`() {
        val src = HereticalDspChainSource(EndingSource(100), null, null, null, null)
        val buf = FloatArray(64 * 2)
        assertEquals(64, src.readInterleaved(buf, 64))
        assertEquals(36, src.readInterleaved(buf, 64))
        arm(src, 300)
        var flushed = 0
        val sizes = ArrayList<Int>()
        while (!src.isExhausted) {
            val n = src.readInterleaved(buf, 64)
            assertTrue("a flush read must return frames while the tail is owed", n > 0)
            flushed += n
            sizes.add(n)
            assertTrue("runaway flush", sizes.size < 20)
        }
        assertEquals(listOf(64, 64, 64, 64, 44), sizes)
        assertEquals(300, flushed)
        assertEquals(0, src.readInterleaved(buf, 64))
    }

    private fun tailArmed(eq: com.voxmachinaaudio.player.engine.dsp.EqProcessor): Boolean {
        val f = eq.javaClass.getDeclaredField("tailArmed")
        f.isAccessible = true
        return f.getBoolean(eq)
    }

    /**
     * TA1 (what tested): the assembler's arming of the end-of-stream tail HOLDS the stages' pending edges, and a seek releases them. With a live EqProcessor in the chain (the JVM fallback; the processor's `tailArmed` flag is
     *   read by reflection): before the source ends `tailArmed` is false; the first read after the source ended (which arms the tail) sets it true; `clearExhaustion()` (the seek's reset, which also reopens the source) sets it false again (the next read is then Starved, not
     *   Exhausted); and when the track ends again the re-arm sets it true once more. The flag is the one the processor's edge adoption consults (`pendingEdge != NONE && !tailArmed`, pinned in StageEdgeWiringStructureTest).
     * TA2 (user-observable): no EQ or room-correction crossfade starts in the last frames of a track (its tail is being flushed), and a seek frees the stages to take edits again.
     * TA3 (semantics): campaign 13.35 H2 ("no install while the end-of-stream tail is armed") and the tail-drain contract; DECLARED SEAM: the processor's edge installation itself needs the native library, so only the arming handshake is run here.
     */
    @Test
    fun `arming the tail holds the stage edges and a seek releases them`() {
        val eq = com.voxmachinaaudio.player.engine.dsp.EqProcessor(44100)
        val src = endedSource(64)
        val assembler = FloatPayloadAssembler(
            source = src, spec = spec, framesPerChunk = 64, bitPerfect = false,
            eqProcessorProvider = { eq }, ledger = IntegrityLedger(16),
        )
        val packed = ByteArray(64 * 2 * 3)
        assertFalse("not armed before the end", tailArmed(eq))
        assertTrue(assembler.assembleChunk(64, packed) is AssembleResult.Produced)
        assertFalse("real frames flowing: not armed", tailArmed(eq))
        assertTrue(assembler.assembleChunk(64, packed) is AssembleResult.Exhausted)
        assertTrue("the first read after the end arms the tail and holds the edges", tailArmed(eq))
        assembler.clearExhaustion()
        assertFalse("a seek releases the held edges", tailArmed(eq))
        assertTrue("after the seek the source is empty and not ended: Starved", assembler.assembleChunk(64, packed) is AssembleResult.Starved)
        assertFalse("starved is not the end: still released", tailArmed(eq))
        src.buffer.signalEndOfStream()  // the track ends again
        assertTrue(assembler.assembleChunk(64, packed) is AssembleResult.Exhausted)
        assertTrue("re-armed after the release", tailArmed(eq))
        eq.destroy()
    }

    private fun source(path: String): String {
        val c = listOf(File(path), File("app/$path"), File("../app/$path")).firstOrNull { it.exists() } ?: error("not found: $path")
        return c.readText()
    }

    /**
     * TA1 (what tested): reads FloatPayloadAssembler.kt, PacedStreamingSession.kt and PayloadAssembler.kt as text: (a) in the assembler the tail flush (`nextDspTailFrames`) comes BEFORE
     *   the Passage `drainTail` and both before `AssembleResult.Exhausted` in the exhausted branch; (b) the pacing loop's end-of-stream exit reads `isExhausted && !assembler.owesTail`;
     *   (c) PayloadAssembler declares `owesTail` with a default of false, so every other assembler (integer, DSD, modulated) keeps its old exit.
     * TA2 (user-observable): the order that decides whether the final block of audio is heard: the chain's tail goes out first, then a Passage mix fades, then the stream ends.
     * TA3 (semantics): campaign G2 audit (tail drain) and the Woven Passage's end-of-queue drain (hold, then fade): the two end-of-stream sources of audio are ordered, not raced.
     */
    @Test
    fun `tail flush precedes the Passage drain precedes Exhausted and the pacing loop honours owesTail`() {
        val fpa = source("src/main/java/com/voxmachinaaudio/player/engine/session/FloatPayloadAssembler.kt")
        val flush = fpa.indexOf("nextDspTailFrames(chunkFrames)")
        val drain = fpa.indexOf("host.drainTail(floatBuf, chunkFrames)")
        val exhausted = fpa.indexOf("return AssembleResult.Exhausted", drain)
        assertTrue("flush site not found", flush > 0)
        assertTrue("Passage drain not found", drain > 0)
        assertTrue("the tail flush must come before the Passage drain", flush < drain)
        assertTrue("Exhausted must come after the drain", exhausted > drain)
        val pss = source("src/main/java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt")
        assertTrue("the pacing loop's exit must read owesTail", pss.contains("assembler!!.isExhausted && !assembler.owesTail"))
        val pa = source("src/main/java/com/voxmachinaaudio/player/engine/session/PayloadAssembler.kt")
        assertTrue("PayloadAssembler.owesTail must default to false", Regex("""val owesTail: Boolean get\(\) = false""").containsMatchIn(pa))
    }
}
