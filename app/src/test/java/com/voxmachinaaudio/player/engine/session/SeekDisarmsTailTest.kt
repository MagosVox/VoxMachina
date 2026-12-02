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
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Anchored Ceiling, campaign close, B3: a seek on a FLOAT session voids an armed end-of-stream tail even when the seek takes the direct buffer
 * reset (`activeFloatPipelineBuffer?.resetForSeek()`), which skips `clearExhaustion()` (the only disarm before the cure). The pacing loop now calls
 * [PayloadAssembler.disarmTail] after its EOS clear at both seek sites.
 *
 * DECLARED SEAMS. The assembler half drives the REAL [FloatPayloadAssembler] with the real EQ (JVM fallback: its hold flag is real, its tail 0) and the real room over
 * [SparseRoomOps], and performs the seek site's two steps by hand (`buffer.resetForSeek()`, then `disarmTail()`), in the site's order. The loop half is TEXT:
 * site 1 (Phase 1's seek gate) is also executed in the real loop by PacedStreamingSessionTailCreditAndSeekTest; site 2 (Phase 2's drain-wait seek) is reached only
 * with the reservoir strategy (a JNI NativeUsbByteSink: `if (!isReservoirStrategy) break` precedes Phase 2), so on the JVM it is structure only.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class SeekDisarmsTailTest {

    private val spec = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    /**
     * TA1 (what tested): 2,048 content frames (ended) through the real assembler with the EQ and a 64-tap room; a 4,096-tap flip is committed after the content;
     *   the first flush read arms the tail at 1,024 + 64 - 1 = 1,087 (1,024 flushed, 63 owed) and holds both stages' edges (the flip stays pending, the room busy).
     *   CONTROL (the gap the cure closes): the buffer's direct seek reset ALONE leaves the tail armed (owesTail true: 63 still counted) and both stages held, and a
     *   read on the reset, empty buffer is Starved and leaves them held (a starved read never disarms). Then `disarmTail()`, the cure's call: owesTail false, both
     *   stages released, before any read that returns frames; the released flip then runs to completion on frames fed straight to the room (figure 1,024 + 4,096 - 1 =
     *   5,119). The next end of stream arms a FRESH whole tail: 2,048 new frames, ended, read to Exhausted, give 2,048 + 5,119 frames.
     * TA2 (user-observable): a seek during the room's ring-out drops the unplayed decay, frees a pending EQ or room change at once, and the next end of the track plays a whole decay.
     * TA3 (semantics): B3 ("after any seek on a float session with the tail armed, owesTail false and holdEdges(false) reaches the EQ and the room before any read"); section 15 P2 (the `?:` skipped disarmTail).
     *   owesTail is false for the PAIR the site performs (the reset makes the source not exhausted; disarmTail drops the countdown); disarmTail alone on a still-ended source reads owesTail true by its unarmed branch.
     */
    @Test
    fun `the direct buffer reset alone leaves the tail armed and disarmTail voids it before any read`() {
        val eq = EqProcessor(44100)
        val room = ConvolverProcessor(44100, 2, 1024, SparseRoomOps.ir(64), SparseRoomOps())
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 4_096)
        val src = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(2_048 * 2) { 0.25f }, 0, 2_048); buffer.signalEndOfStream()
        val a = FloatPayloadAssembler(
            source = src, spec = spec, framesPerChunk = 1024, bitPerfect = false,
            eqProcessorProvider = { eq }, convolverProcessorProvider = { room }, ledger = IntegrityLedger(16),
        )
        val packed = ByteArray(1024 * 2 * 3)
        assertTrue(a.assembleChunk(1024, packed) is AssembleResult.Produced)
        assertTrue(a.assembleChunk(1024, packed) is AssembleResult.Produced)
        assertTrue(room.commitFlip(room.prepareFlip(SparseRoomOps.ir(4_096)) ?: error("flip")))
        assertEquals(1_024, (a.assembleChunk(1024, packed) as AssembleResult.Produced).framesProduced)
        assertEquals(1_087, room.tailFrames)
        assertTrue(a.owesTail); assertTrue(SparseRoomOps.edgesHeld(eq)); assertTrue(SparseRoomOps.edgesHeld(room)); assertTrue(room.isBusy)

        buffer.resetForSeek()
        assertTrue("control: the direct reset alone leaves the countdown armed", a.owesTail)
        assertTrue("control: the EQ stays held", SparseRoomOps.edgesHeld(eq))
        assertTrue("control: the room stays held", SparseRoomOps.edgesHeld(room))
        assertTrue("an empty reset buffer is Starved", a.assembleChunk(1024, packed) is AssembleResult.Starved)
        assertTrue("a starved read does not disarm", SparseRoomOps.edgesHeld(room) && a.owesTail)

        a.disarmTail()
        assertFalse("the seek voided the tail", a.owesTail)
        assertFalse("holdEdges(false) reached the EQ", SparseRoomOps.edgesHeld(eq))
        assertFalse("holdEdges(false) reached the room", SparseRoomOps.edgesHeld(room))
        var fed = 0
        while (room.isBusy && fed < 60_000) { room.process(FloatArray(882), 441); fed += 441 }
        assertFalse("the released flip ran to completion", room.isBusy)
        assertEquals(5_119, room.tailFrames)

        buffer.write(FloatArray(2_048 * 2) { 0.25f }, 0, 2_048); buffer.signalEndOfStream()
        var total = 0
        var guard = 0
        while (guard++ < 100) {
            val r = a.assembleChunk(1024, packed)
            if (r is AssembleResult.Exhausted) break
            total += (r as AssembleResult.Produced).framesProduced
        }
        assertEquals("the next end arms a fresh whole tail", 2_048 + 5_119, total)
        eq.destroy(); room.destroy()
    }

    private fun src(path: String): String =
        listOf(File(path), File("app/$path"), File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")

    /**
     * TA1 (what tested): as text. PacedStreamingSession calls `assembler?.disarmTail()` exactly twice; each call sits inside a seek gate (after
     *   `pendingSeek.getAndSet(null)`), AFTER that gate's `activeFloatPipelineBuffer?.resetForSeek()` / `?: assembler?.clearExhaustion()` pair, and BEFORE the gate's
     *   `continue` with no `assembleChunk(` between the call and the `continue` (so no read precedes it). PayloadAssembler declares `fun disarmTail() {}` (a no-op default for the
     *   integer, DSD and modulated assemblers) and FloatPayloadAssembler overrides it, its body releasing both stages (`holdEdges(false)` on the EQ and the convolver).
     * TA2 / TA3: B3 (both seek sites, ~:2700 Phase 1 and ~:3263 Phase 2). STRUCTURE ONLY for site 2 (see the class comment).
     */
    @Test
    fun `both seek sites disarm the tail after the EOS clear and before the next read`() {
        val s = src("src/main/java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt")
        val calls = Regex("""assembler\?\.disarmTail\(\)""").findAll(s).map { it.range.first }.toList()
        assertEquals("both seek sites", 2, calls.size)
        for (at in calls) {
            val gate = s.lastIndexOf("val claimedSeek = pendingSeek.getAndSet(null)", at)
            val reset = s.lastIndexOf("activeFloatPipelineBuffer?.resetForSeek()", at)
            val clear = s.lastIndexOf("?: assembler?.clearExhaustion()", at)
            val cont = s.indexOf("continue", at)
            assertTrue("inside a seek gate ($at)", gate in 0 until reset)
            assertTrue("after the EOS clear pair ($at)", reset < clear && clear < at)
            assertFalse("no read between the disarm and the gate's continue ($at)", s.substring(at, cont).contains("assembleChunk("))
        }
        val pa = src("src/main/java/com/voxmachinaaudio/player/engine/session/PayloadAssembler.kt")
        assertTrue(pa.contains("fun disarmTail() {}"))
        val fpa = src("src/main/java/com/voxmachinaaudio/player/engine/session/FloatPayloadAssembler.kt")
        val body = fpa.substring(fpa.indexOf("override fun disarmTail()"), fpa.indexOf("override val owesTail"))
        assertTrue(body.contains("eqProcessorProvider()?.holdEdges(false)"))
        assertTrue(body.contains("convolverProcessorProvider()?.holdEdges(false)"))
    }
}
