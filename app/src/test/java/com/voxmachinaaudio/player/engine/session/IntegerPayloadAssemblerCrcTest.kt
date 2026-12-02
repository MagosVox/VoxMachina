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
import com.voxmachinaaudio.player.audio.source.BufferedPcmByteSource
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

/**
 * Sealed Witness — IntegerPayloadAssembler CRC path correctness.
 *
 * Pins the four behaviours introduced in the Ledger of the Sealed Witness campaign:
 *
 *   1. [sourceCrc] accumulates after assembleChunk.
 *   2. Ledger receives an entry at the correct cumulative-byte position.
 *   3. Successive chunks produce monotonically increasing [sourceBytesHashed]
 *      and both ledger entries survive lookup.
 *   4. [resetIntegrityCrcs] zeros counters and bumps the ledger generation so
 *      prior lookups return null.
 *
 * Also covers the S24_IN_32 zero-padding path: formatted output is 4 bytes/sample,
 * wider than the 3-byte source. The CRC must hash the *formatted* bytes (reservoir
 * content), not the raw source bytes — so [sourceBytesHashed] grows at the transport
 * width, not the source width.
 */
class IntegerPayloadAssemblerCrcTest {

    // =========================================================================
    // Shared spec constants
    // =========================================================================

    /** S16_LE stereo — simplest direct-pass case: 2 source bytes == 2 transport bytes. */
    private val specS16 = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        subslotSize = 2,
        bitResolution = 16,
        payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 1,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 384,
    )

    /**
     * S24_IN_32 stereo — zero-padding path: 3 source bytes → 4 transport bytes per sample.
     * This is the case the Sealed Witness was specifically designed for.
     */
    private val specS24in32 = StreamSpec(
        sampleRateHz = 96000,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_IN_32,
        endpointAddress = 1,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 768,
    )

    // =========================================================================
    // Factory helpers — match AssemblerFrameLawTest style exactly
    // =========================================================================

    /**
     * Build an [IntegerPayloadAssembler] with [totalFrames] of deterministic data
     * pre-loaded into the buffer.  EOS is always signalled so exhaustion tests work.
     *
     * @param spec Transport stream spec.
     * @param framesPerChunk Chunk size forwarded to the assembler.
     * @param totalFrames Total frames written into the buffer.
     * @param sourceBytesPerSample Byte width of the source samples.
     * @param fillByte Byte value used to fill the source buffer (non-zero by default
     *   so the CRC32 is non-zero after any chunk).
     * @param ledger Optional custom ledger; defaults to the assembler's own 16-slot ledger.
     */
    private fun makeAssembler(
        spec: StreamSpec,
        framesPerChunk: Int,
        totalFrames: Int,
        sourceBytesPerSample: Int,
        fillByte: Byte = 0x5A,
        ledger: IntegrityLedger = IntegrityLedger(64),
    ): IntegerPayloadAssembler {
        val sourceBytesPerFrame = spec.channelCount * sourceBytesPerSample
        val buffer = PcmByteBuffer(
            bytesPerFrame = sourceBytesPerFrame,
            capacityFrames = totalFrames + 64,
        )
        val source = BufferedPcmByteSource(
            format = SourceFormat(spec.sampleRateHz, spec.channelCount, spec.bitResolution),
            buffer = buffer,
            sourceBytesPerSample = sourceBytesPerSample,
        )
        if (totalFrames > 0) {
            val bytes = ByteArray(totalFrames * sourceBytesPerFrame) { fillByte }
            buffer.write(bytes, 0, totalFrames)
        }
        buffer.signalEndOfStream()
        return IntegerPayloadAssembler(
            byteSource = source,
            spec = spec,
            framesPerChunk = framesPerChunk,
            sourceBytesPerSample = sourceBytesPerSample,
            bytesPerFrame = spec.channelCount * spec.subslotSize,
            ledger = ledger,
        )
    }

    /** Assemble one chunk and assert it produced data; return the Produced result. */
    private fun assembleOneChunk(
        assembler: IntegerPayloadAssembler,
        spec: StreamSpec,
        framesPerChunk: Int,
    ): AssembleResult.Produced {
        val bytesPerFrame = spec.channelCount * spec.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)
        val result = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue("Expected Produced, got $result", result is AssembleResult.Produced)
        return result as AssembleResult.Produced
    }

    // =========================================================================
    // 1. Source CRC accumulation (S16 direct-pass)
    // =========================================================================

    @Test
    fun `source CRC is non-zero and bytes hashed equals formatted byte count after one chunk`() {
        val framesPerChunk = 64
        val assembler = makeAssembler(specS16, framesPerChunk, framesPerChunk, sourceBytesPerSample = 2)

        assertEquals("CRC must be zero before any chunk", 0L, assembler.sourceCrc.value)
        assertEquals("sourceBytesHashed must be zero before any chunk", 0L, assembler.sourceBytesHashed)

        val produced = assembleOneChunk(assembler, specS16, framesPerChunk)

        val expectedBytes = produced.packed.bytes.size.toLong()
        assertTrue("sourceCrc.value must be non-zero after hashing non-zero data",
            assembler.sourceCrc.value != 0L)
        assertEquals(
            "sourceBytesHashed must equal formatted output byte count",
            expectedBytes,
            assembler.sourceBytesHashed,
        )
    }

    @Test
    fun `source CRC is non-zero and bytes hashed equals formatted byte count -- S24_IN_32 zero-padding path`() {
        // S24_IN_32: source is 3 bytes/sample, formatted output is 4 bytes/sample.
        // sourceBytesHashed must track the 4-byte (transport) width.
        val framesPerChunk = 48
        val assembler = makeAssembler(specS24in32, framesPerChunk, framesPerChunk, sourceBytesPerSample = 3)

        val produced = assembleOneChunk(assembler, specS24in32, framesPerChunk)

        val expectedBytes = produced.packed.bytes.size.toLong()
        // For 48 frames stereo S24_IN_32: 48 × 2ch × 4 bytes = 384
        assertEquals("S24_IN_32: formatted output should use 4 bytes/sample",
            (framesPerChunk * specS24in32.channelCount * specS24in32.subslotSize).toLong(),
            expectedBytes,
        )
        assertTrue("sourceCrc.value must be non-zero after S24_IN_32 chunk",
            assembler.sourceCrc.value != 0L)
        assertEquals(
            "sourceBytesHashed must equal formatted (transport-width) bytes, not source bytes",
            expectedBytes,
            assembler.sourceBytesHashed,
        )
        // Confirm it does NOT equal the raw source byte count
        val rawSourceBytes = (framesPerChunk * specS24in32.channelCount * 3).toLong()
        assertTrue(
            "sourceBytesHashed must differ from raw source bytes for S24_IN_32",
            assembler.sourceBytesHashed != rawSourceBytes,
        )
    }

    // =========================================================================
    // 2. Ledger append — entry exists at sourceBytesHashed with matching CRC
    // =========================================================================

    @Test
    fun `ledger entry is appended at sourceBytesHashed with correct CRC after one chunk`() {
        val framesPerChunk = 64
        val ledger = IntegrityLedger(64)
        val assembler = makeAssembler(specS16, framesPerChunk, framesPerChunk,
            sourceBytesPerSample = 2, ledger = ledger)

        assembleOneChunk(assembler, specS16, framesPerChunk)

        val bytePos = assembler.sourceBytesHashed
        val expectedCrc = assembler.sourceCrc.value
        val entry = ledger.lookup(ledger.generation, bytePos)

        assertNotNull("Ledger must have an entry at sourceBytesHashed=$bytePos", entry)
        assertEquals(
            "Ledger entry CRC must match assembler sourceCrc.value",
            expectedCrc, entry!!.crc,
        )
        assertEquals(
            "Ledger entry generation must match current ledger generation",
            ledger.generation, entry.generation,
        )
    }

    @Test
    fun `ledger CRC matches independent CRC32 of packed output bytes`() {
        // Compute the CRC independently and verify the ledger records the same value.
        val framesPerChunk = 64
        val ledger = IntegrityLedger(64)
        val assembler = makeAssembler(specS16, framesPerChunk, framesPerChunk,
            sourceBytesPerSample = 2, ledger = ledger)

        val produced = assembleOneChunk(assembler, specS16, framesPerChunk)

        val independent = CRC32()
        independent.update(produced.packed.bytes, 0, produced.packed.bytes.size)
        val expectedCrc = independent.value

        val entry = ledger.lookup(ledger.generation, assembler.sourceBytesHashed)
        assertNotNull("Entry must exist in ledger", entry)
        assertEquals(
            "Ledger CRC must equal independently computed CRC of packed output",
            expectedCrc, entry!!.crc,
        )
    }

    @Test
    fun `ledger CRC matches independent CRC32 of packed output bytes -- S24_IN_32`() {
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeAssembler(specS24in32, framesPerChunk, framesPerChunk,
            sourceBytesPerSample = 3, ledger = ledger)

        val produced = assembleOneChunk(assembler, specS24in32, framesPerChunk)

        val independent = CRC32()
        independent.update(produced.packed.bytes, 0, produced.packed.bytes.size)

        val entry = ledger.lookup(ledger.generation, assembler.sourceBytesHashed)
        assertNotNull("S24_IN_32 entry must exist in ledger", entry)
        assertEquals(
            "S24_IN_32 ledger CRC must equal independent CRC of formatted transport bytes",
            independent.value, entry!!.crc,
        )
    }

    // =========================================================================
    // 3. Multiple chunks accumulate monotonically
    // =========================================================================

    @Test
    fun `two successive chunks produce monotonically increasing sourceBytesHashed`() {
        val framesPerChunk = 64
        val totalFrames = framesPerChunk * 2
        val assembler = makeAssembler(specS16, framesPerChunk, totalFrames, sourceBytesPerSample = 2)

        val bytesPerChunk = (framesPerChunk * specS16.channelCount * specS16.subslotSize).toLong()

        assembleOneChunk(assembler, specS16, framesPerChunk)
        val afterChunk1 = assembler.sourceBytesHashed

        assembleOneChunk(assembler, specS16, framesPerChunk)
        val afterChunk2 = assembler.sourceBytesHashed

        assertEquals("After chunk 1: sourceBytesHashed must equal one chunk's bytes",
            bytesPerChunk, afterChunk1)
        assertEquals("After chunk 2: sourceBytesHashed must equal two chunks' bytes",
            bytesPerChunk * 2, afterChunk2)
        assertTrue("sourceBytesHashed must be strictly increasing",
            afterChunk2 > afterChunk1)
    }

    @Test
    fun `ledger entries for both chunks are independently retrievable`() {
        val framesPerChunk = 64
        val totalFrames = framesPerChunk * 2
        val ledger = IntegrityLedger(64)
        val assembler = makeAssembler(specS16, framesPerChunk, totalFrames,
            sourceBytesPerSample = 2, ledger = ledger)

        assembleOneChunk(assembler, specS16, framesPerChunk)
        val posAfterChunk1 = assembler.sourceBytesHashed

        assembleOneChunk(assembler, specS16, framesPerChunk)
        val posAfterChunk2 = assembler.sourceBytesHashed

        val gen = ledger.generation

        val entry1 = ledger.lookup(gen, posAfterChunk1)
        val entry2 = ledger.lookup(gen, posAfterChunk2)

        assertNotNull("Ledger entry for chunk 1 position must be retrievable", entry1)
        assertNotNull("Ledger entry for chunk 2 position must be retrievable", entry2)
        assertTrue("CRC after chunk 2 should differ from CRC after chunk 1 (running accumulation)",
            entry1!!.crc != entry2!!.crc)
    }

    @Test
    fun `CRC after two identical chunks differs from CRC after one chunk`() {
        // Because CRC32 is a running hash, appending more data always changes the value
        // (with overwhelming probability for non-trivial input).
        val framesPerChunk = 64
        val totalFrames = framesPerChunk * 2
        val assembler = makeAssembler(specS16, framesPerChunk, totalFrames, sourceBytesPerSample = 2)

        assembleOneChunk(assembler, specS16, framesPerChunk)
        val crcAfter1 = assembler.sourceCrc.value

        assembleOneChunk(assembler, specS16, framesPerChunk)
        val crcAfter2 = assembler.sourceCrc.value

        assertTrue("Running CRC must change after second chunk", crcAfter2 != crcAfter1)
    }

    // =========================================================================
    // 4. resetIntegrityCrcs clears all CRC state and bumps ledger generation
    // =========================================================================

    @Test
    fun `resetIntegrityCrcs resets sourceCrc to zero`() {
        val framesPerChunk = 64
        val assembler = makeAssembler(specS16, framesPerChunk, framesPerChunk, sourceBytesPerSample = 2)

        assembleOneChunk(assembler, specS16, framesPerChunk)
        assertTrue("Pre-condition: CRC must be non-zero before reset",
            assembler.sourceCrc.value != 0L)

        assembler.resetIntegrityCrcs()

        assertEquals("sourceCrc.value must be 0 after reset", 0L, assembler.sourceCrc.value)
    }

    @Test
    fun `resetIntegrityCrcs resets sourceBytesHashed to zero`() {
        val framesPerChunk = 64
        val assembler = makeAssembler(specS16, framesPerChunk, framesPerChunk, sourceBytesPerSample = 2)

        assembleOneChunk(assembler, specS16, framesPerChunk)
        assertTrue("Pre-condition: sourceBytesHashed must be non-zero before reset",
            assembler.sourceBytesHashed > 0L)

        assembler.resetIntegrityCrcs()

        assertEquals("sourceBytesHashed must be 0 after reset", 0L, assembler.sourceBytesHashed)
    }

    @Test
    fun `resetIntegrityCrcs bumps ledger generation so prior lookups return null`() {
        val framesPerChunk = 64
        val ledger = IntegrityLedger(64)
        val assembler = makeAssembler(specS16, framesPerChunk, framesPerChunk * 2,
            sourceBytesPerSample = 2, ledger = ledger)

        assembleOneChunk(assembler, specS16, framesPerChunk)
        val posBeforeReset = assembler.sourceBytesHashed
        val genBeforeReset = ledger.generation

        // Entry should be visible before reset
        assertNotNull("Pre-condition: ledger entry must be found before reset",
            ledger.lookup(genBeforeReset, posBeforeReset))

        assembler.resetIntegrityCrcs()

        // Old generation lookup must now return null
        assertNull(
            "Lookup for old generation must return null after reset",
            ledger.lookup(genBeforeReset, posBeforeReset),
        )
        // New generation is incremented
        assertEquals("Ledger generation must have incremented",
            genBeforeReset + 1, ledger.generation)
    }

    // =========================================================================
    // 4b. resetIntegrityCrcsToGeneration — Gate Sealed Witness gen-sync (T14 double-flush)
    // =========================================================================

    @Test
    fun `resetIntegrityCrcsToGeneration slaves ledger to target and subsequent appends match native gen`() {
        // Models the T14 post-double-flush reset: native gen advanced by +2,
        // Kotlin slaves ledger to target=2. The next assembleChunk must tag
        // the entry with gen=2 so buildIntegrity's lookup(nativeGen=2, bytes)
        // succeeds. Gen-drift regression test for the Sealed Witness defect.
        val framesPerChunk = 64
        val ledger = IntegrityLedger(64)
        val assembler = makeAssembler(specS16, framesPerChunk, framesPerChunk * 4,
            sourceBytesPerSample = 2, ledger = ledger)

        // Simulate pre-cut activity at gen 0.
        assembleOneChunk(assembler, specS16, framesPerChunk)
        assertEquals(0, ledger.generation)

        // T14 double-flush equivalent: native gen advanced to 2.
        assembler.resetIntegrityCrcsToGeneration(2)
        assertEquals("Ledger generation must be slaved to target", 2, ledger.generation)
        assertEquals("sourceCrc must reset", 0L, assembler.sourceCrc.value)
        assertEquals("sourceBytesHashed must reset", 0L, assembler.sourceBytesHashed)

        // Next chunk appends with gen=2. Lookup at native gen 2 must succeed.
        assembleOneChunk(assembler, specS16, framesPerChunk)
        val newBytes = assembler.sourceBytesHashed
        val entry = ledger.lookup(2, newBytes)
        assertNotNull("Post-reset entry must be found at target generation", entry)
        assertEquals("Entry generation must equal target", 2, entry!!.generation)

        // Drift regression: lookup at target+1 (the broken path) must NOT match.
        assertNull("Drifted lookup at target+1 must fail (regression guard)",
            ledger.lookup(3, newBytes))
    }

    // =========================================================================
    // 5. Partial final chunk — source exhausted before chunkFrames
    // =========================================================================

    @Test
    fun `partial final chunk -- sourceBytesHashed equals framesProduced times bytesPerFrame`() {
        // Source has only 20 frames; chunkFrames is 48. The assembler must hash only
        // the bytes it actually produced — not the full 48-frame chunk width.
        // This pins the boundary: sourceBytesHashed grows at transport-width, never over-counts.
        val framesPerChunk = 48
        val sourceFrames = 20   // fewer than one full chunk
        val ledger = IntegrityLedger(64)
        val assembler = makeAssembler(specS16, framesPerChunk, sourceFrames,
            sourceBytesPerSample = 2, ledger = ledger)

        val bytesPerFrame = specS16.channelCount * specS16.subslotSize
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)
        val result = assembler.assembleChunk(framesPerChunk, packedBuf)

        assertTrue("Expected Produced for partial chunk, got $result", result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced

        assertTrue("framesProduced must be < chunkFrames for partial chunk",
            produced.framesProduced < framesPerChunk)
        assertEquals("framesProduced must equal source frame count",
            sourceFrames, produced.framesProduced)

        val expectedBytesHashed = produced.framesProduced.toLong() * bytesPerFrame
        assertEquals("sourceBytesHashed must equal framesProduced × bytesPerFrame (not chunkFrames × bytesPerFrame)",
            expectedBytesHashed, assembler.sourceBytesHashed)

        // Ledger entry must exist at exactly sourceBytesHashed
        val entry = ledger.lookup(ledger.generation, assembler.sourceBytesHashed)
        assertNotNull("Ledger entry must exist at sourceBytesHashed after partial chunk", entry)

        // Independent CRC of the actual produced bytes must match the ledger entry
        val independent = CRC32()
        independent.update(produced.packed.bytes, 0, produced.packed.bytes.size)
        assertEquals("Ledger CRC must equal independent CRC of partial chunk's produced bytes",
            independent.value, entry!!.crc)
    }

    @Test
    fun `after reset assembleChunk accumulates fresh CRC correctly`() {
        // Full lifecycle: chunk → reset → chunk again.
        // The second chunk's CRC must equal a fresh independent CRC of its own bytes.
        val framesPerChunk = 64
        val ledger = IntegrityLedger(64)
        val totalFrames = framesPerChunk * 2

        // Need two separate assemblers or a single one with enough frames.
        // We'll use one assembler with 2 chunks worth of data.
        val assembler = makeAssembler(specS16, framesPerChunk, totalFrames,
            sourceBytesPerSample = 2, ledger = ledger)

        // Consume chunk 1
        assembleOneChunk(assembler, specS16, framesPerChunk)
        val crcAfterChunk1 = assembler.sourceCrc.value
        assertTrue("Pre-condition: CRC must be non-zero after chunk 1", crcAfterChunk1 != 0L)

        // Reset — simulates seek
        assembler.resetIntegrityCrcs()
        assertEquals("Post-reset: sourceCrc.value must be 0", 0L, assembler.sourceCrc.value)
        assertEquals("Post-reset: sourceBytesHashed must be 0", 0L, assembler.sourceBytesHashed)

        // Consume chunk 2 (same data pattern — buffer has more bytes pre-loaded)
        val produced2 = assembleOneChunk(assembler, specS16, framesPerChunk)

        val independent = CRC32()
        independent.update(produced2.packed.bytes, 0, produced2.packed.bytes.size)

        assertEquals(
            "After reset, fresh CRC must equal independent CRC of chunk 2's bytes",
            independent.value, assembler.sourceCrc.value,
        )
        // Ledger entry at new generation must be present
        val newGen = ledger.generation
        val newPos = assembler.sourceBytesHashed
        val entry = ledger.lookup(newGen, newPos)
        assertNotNull("After reset, ledger must have entry at new generation", entry)
        assertEquals("Post-reset ledger CRC must match sourceCrc.value",
            assembler.sourceCrc.value, entry!!.crc)
    }
}
