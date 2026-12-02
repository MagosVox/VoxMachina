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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.engine.session.AssembleResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Rite of the Shaped Bit, Gate 2-A fixup R9(iii) - the chain's BYTES, end to end on the JVM:
 * decoder -> [ModulatingDsdByteReader] -> [BufferedDsdByteSourcePipeline] (its real producer thread and
 * ring) -> [DsdNativePayloadAssembler] configured exactly as the DSD_MODULATED arm of
 * `PacedStreamingSession` configures it (4 DSD bytes per channel per frame, MSB-first, no reversal).
 * DECLARED fakes (TA3): the scripted decoder and the scripted unit whose planar content is
 * deterministic (`modulationTag`). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedChainBytesTest {

    /** Runs the chain to exhaustion; returns the wire bytes and the packed-frame count. */
    private fun chain(tailBytes: Int, carry: Boolean): Pair<ByteArray, Int> {
        val decoder = ScriptedPcmSource(totalFrames = 300L)
        val reader = ModulatingDsdByteReader(
            decoder = decoder, target = DsdRate.DSD64, feed = decoder,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2, tailBytes = tailBytes) },
        )
        val pipeline = BufferedDsdByteSourcePipeline.wrap(reader, reader.channelCount, reader.dsdRateHz, DsdRate.DSD64)
        val assembler = DsdNativePayloadAssembler(
            dsdSource = pipeline.source, channelCount = 2, bytesPerFrame = 8, dsdBytesPerSample = 4, reverseBits = false,
            carryUnalignedTail = carry,
        )
        assertTrue("the first fill must land", pipeline.startAndAwaitFill(5, TimeUnit.SECONDS))

        val wire = java.io.ByteArrayOutputStream()
        var frames = 0
        val deadline = System.nanoTime() + 10_000_000_000L
        val chunk = ByteArray(64 * 8)
        loop@ while (System.nanoTime() < deadline) {
            when (val r = assembler.assembleChunk(64, chunk)) {
                is AssembleResult.Produced -> {
                    wire.write(r.packed.bytes, 0, r.framesProduced * 8)
                    frames += r.framesProduced
                }
                // TA1: the exhaustive `when` gains the Held variant (Rite of the Woven Passage, G1b-i); a Held result
                //   fails the test, because the modulated assembler under test has no Passage host.
                // TA2: a DSD listener never has frames held back: every chunk read reaches the DAC in the same read.
                // TA3: preserves the Regent's invariant that DSD is unaltered by the Passage (G1b-1: Held is never
                //   produced off Wide).
                AssembleResult.Held -> throw AssertionError("a modulated assembler must never produce Held")
                AssembleResult.Starved -> Thread.sleep(1)
                AssembleResult.Exhausted -> break@loop
            }
        }
        pipeline.stopAndJoin()
        return wire.toByteArray() to frames
    }

    /**
     * TA1 (what tested): A 300-frame stereo source modulates to 300 x 8 = 2 400 DSD bytes per channel;
     *   the assembler, polled in 64-frame chunks until exhaustion, produces exactly 600 packed frames
     *   of 8 bytes (4 800 bytes), and every packed byte equals the unit's tag for its channel and
     *   per-channel index: byte `b` of channel `ch` in packed frame `f` is `modulationTag(ch, f * 4 + b)`
     *   across chunk boundaries. A transposition fault, a chunk-stride fault, a dropped or repeated
     *   chunk, or a reader that returned a wrong count would break the equality.
     * TA2 (user-observable): The bytes the DAC receives for a modulated track are exactly the bytes the
     *   modulator produced, in the wire's channel-interleaved order, with nothing dropped, repeated or
     *   reordered at the reader/ring/assembler seams (no click, no channel swap).
     * TA3 (semantics): The planar stride law (stride = bytes returned) of `DsdByteReader.readBytes`
     *   through the ring, and the DSD_MODULATED assembler configuration in `PacedStreamingSession`
     *   (shared raw-byte assembler, subslot 4, MSB-first). The wire layout is the pre-existing native
     *   one; the test claims bytes and order only.
     */
    @Test
    fun `the assembler delivers the modulator's bytes in wire order, whole and unrepeated`() {
        val (bytes, frames) = chain(tailBytes = 0, carry = true)
        assertEquals(600, frames)
        assertEquals(4_800, bytes.size)
        for (f in 0 until 600) for (ch in 0 until 2) for (b in 0 until 4) {
            val got = bytes[f * 8 + ch * 4 + b]
            assertEquals("frame $f ch $ch byte $b", modulationTag(ch, f * 4 + b), got)
        }
    }

    /**
     * TA1 (what tested): A 300-frame source whose unit ends with a 2-byte tail (`tailBytes = 2`: 2 400 +
     *   2 = 2 402 bytes per channel, 2 402 mod 4 = 2, hand-figured) delivers, with the remainder carry on
     *   (`carryUnalignedTail`, as the modulated arm configures it), 601 packed frames = 4 808 wire bytes:
     *   the first 600 frames carry the tags of per-channel bytes 0..2 399, and the 601st frame carries each
     *   channel's two tail bytes (tags 2 400 and 2 401) followed by two DSD idle bytes (0x69, the
     *   MSB-first idle pattern). Every real byte reaches the wire. The same chain with the carry OFF (the
     *   DSD-file behaviour, unchanged) yields 600 frames = 4 800 bytes: the 2-byte tail is dropped, which
     *   is the defect the carry cures and the control that proves the fixture discriminates.
     * TA2 (user-observable): The last bytes the modulator produced for a track are not silently
     *   discarded at the seam between the ring and the wire (no truncated tail, no stream discontinuity).
     * TA3 (semantics): The remainder-carry of `DsdNativePayloadAssembler` (Gate 2-B ITEM 13a, Logis F2):
     *   `total = 2 mod 4` is the case the all-whole-subslot fixture above cannot reach; the idle byte is
     *   the one `assembleSilence` writes. DECLARED fakes: scripted decoder and unit.
     */
    @Test
    fun `a tail of two bytes per channel is carried to the wire and padded with the idle byte`() {
        val (bytes, frames) = chain(tailBytes = 2, carry = true)
        assertEquals(601, frames)
        assertEquals(4_808, bytes.size)
        for (f in 0 until 600) for (ch in 0 until 2) for (b in 0 until 4) {
            assertEquals("frame $f ch $ch byte $b", modulationTag(ch, f * 4 + b), bytes[f * 8 + ch * 4 + b])
        }
        for (ch in 0 until 2) {
            assertEquals("tail byte 0 ch $ch", modulationTag(ch, 2_400), bytes[600 * 8 + ch * 4 + 0])
            assertEquals("tail byte 1 ch $ch", modulationTag(ch, 2_401), bytes[600 * 8 + ch * 4 + 1])
            assertEquals("idle pad 0 ch $ch", 0x69.toByte(), bytes[600 * 8 + ch * 4 + 2])
            assertEquals("idle pad 1 ch $ch", 0x69.toByte(), bytes[600 * 8 + ch * 4 + 3])
        }

        val (dropped, droppedFrames) = chain(tailBytes = 2, carry = false)
        assertEquals("control: without the carry the tail is lost", 600, droppedFrames)
        assertEquals(4_800, dropped.size)
    }
}
