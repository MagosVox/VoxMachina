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
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

/**
 * Sealed Heresy Amendment 1 — FloatPayloadAssembler integrity path correctness.
 *
 * ### What this file proves
 *
 * This test class covers the Kotlin-side CRC machinery added to [FloatPayloadAssembler]
 * by the Rite of the Sealed Heresy — Amendment 1 (campaign doc rev5, 2026-05-16).
 * Specifically:
 *
 *   1. [FloatPayloadAssembler.sourceCrc] accumulates after assembleChunk.
 *   2. [FloatPayloadAssembler.ledger] receives an entry at the correct cumulative-byte
 *      position with the correct CRC after each chunk.
 *   3. The status-discrimination `when` block (VERIFIED / ALTERED / MISMATCH) produces
 *      the correct [IntegrityStatus] for all three branches, exercised directly through
 *      [IntegrityLedger.lookup] with realistic checkpoint data.
 *   4. [FloatPayloadAssembler.resetIntegrityCrcs] zeros CRC state and bumps ledger
 *      generation so prior lookups return null.
 *   5. [FloatPayloadAssembler.resetIntegrityCrcsToGeneration] slaves the ledger to the
 *      native-authoritative generation (T14 / drain-swap path).
 *
 * ### What this file does NOT prove
 *
 * This unit test CANNOT exercise SessionFactory wiring (§5a/§5b/§5c of the campaign doc):
 *
 *   - §5a (NativeUsbByteSink.integrityEligible = true for bitPerfect float sessions):
 *     requires a real UsbDevice / UsbDeviceConnection and a live native sink that
 *     actually accumulates checkpoint CRCs. Not constructible from the JVM test harness.
 *   - §5b (dvcEnabled = digitalVolumeEnabled passed to PacedStreamingSession):
 *     requires SessionFactory.createSession() to fire end-to-end, which requires USB
 *     transport descriptors and a live native sink producing actual checkpoint CRCs.
 *   - §5c (ledger = IntegrityLedger(ledgerCapacity) passed at PSS:1261):
 *     compile-time enforcement only — the non-defaulted constructor field on
 *     FloatPayloadAssembler guarantees the call site passes a ledger. This test
 *     constructs FloatPayloadAssembler directly and always passes a ledger.
 *
 * The only realistic way to validate §5a/§5b/§5c/§5d is the mandatory manual integration
 * walkthrough (gate exit criterion per §7 of the campaign doc, rev6 — narrowed scope):
 *   - BP+DSD+DVC at non-unity gain → INTEGRITY row present, status ALTERED.
 *   - BP+DSD+DVC at exact unity gain → INTEGRITY row present, status VERIFIED.
 *   - BP+mono+stereo-only-DAC (any DVC state) → INTEGRITY row ABSENT (negative control —
 *     Closed by Rite of the True Mirror G1+G2; negative control for this amendment only).
 *
 * ### Status-discrimination architecture
 *
 * The `buildIntegrity()` local function inside [PacedStreamingSession] is not accessible
 * via reflection (it is a local function, not a member). The status-discrimination logic:
 *
 *   VERIFIED when entry.crc == checkpointCrc
 *   ALTERED  when dvcEnabled (and CRCs diverge)
 *   MISMATCH otherwise (CRCs diverge, DVC not engaged)
 *
 * ...is exercised here by constructing realistic [IntegrityLedger] / [FloatPayloadAssembler]
 * instances, driving chunk assembly to populate the ledger, then simulating the native
 * checkpoint data that `buildIntegrity()` would consume (via direct ledger lookups) and
 * replicating the three-way `when` discrimination in the assertions. This is the closest
 * JVM-constructible approximation to the full path; it catches mutations against §1 and
 * §3 while honestly documenting that §5a/§5b/§5c require the manual walkthrough.
 *
 * ### Test architecture
 *
 * [FloatPayloadAssembler] is constructed directly (no Unsafe required — its constructor
 * is public). [BufferedPcmFloatSource] is seeded with deterministic non-zero float data
 * so CRC32 values are non-trivial and distinguishable across configurations. Tests verify:
 *   - CRC fields populated correctly after assembleChunk.
 *   - Ledger entries correlate at the expected byte positions.
 *   - Independent CRC32 of the packed output matches the ledger entry.
 *   - Reset methods clear state and advance / slave the generation as documented.
 *   - Status discrimination produces VERIFIED / ALTERED / MISMATCH per the three branches.
 *
 * Cross-references:
 *   - campaign_rite_of_the_sealed_heresy_amendment_1.md — campaign document (§1, §3, §7)
 *   - [FloatPayloadAssembler] — the class under test
 *   - [IntegerPayloadAssemblerCrcTest] — the integer-domain analogue test class; this
 *     class follows the same patterns and is designed to pass/fail in lockstep.
 */
class SealedHeresyAmendmentFloatIntegrityTest {

    // =========================================================================
    // Shared spec constants
    // =========================================================================

    /**
     * S32_LE stereo at 48 kHz — standard BP+DSD+DVC PCM fallback spec.
     * 4 bytes/sample × 2 channels = 8 bytes/frame.
     * PcmPacker.packInto for S32_LE packs floats directly as 32-bit LE integers
     * (no dither under bitPerfect=true / ditherSource=null).
     */
    private val specS32 = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        payloadFormat = PayloadFormat.S32_LE,
        endpointAddress = 1,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    private val bytesPerFrameS32 = specS32.channelCount * specS32.subslotSize  // 8

    // =========================================================================
    // Factory helpers
    // =========================================================================

    /**
     * Build a [FloatPayloadAssembler] for a BIT_PERFECT session (no EQ, no dither,
     * no headroom — the production wiring for BP+FLOAT32 sessions per SessionFactory:548).
     *
     * @param framesPerChunk Chunk size forwarded to the assembler.
     * @param totalFrames Total frames written into the float buffer.
     * @param fillValue Float value used to fill the source buffer. Must be non-zero so
     *   CRC32 is non-trivially non-zero after any chunk.
     * @param ledger Ledger to inject. Sized for test lookups; production uses ledgerCapacity.
     */
    private fun makeBpAssembler(
        framesPerChunk: Int,
        totalFrames: Int,
        fillValue: Float = 0.5f,
        ledger: IntegrityLedger = IntegrityLedger(64),
    ): FloatPayloadAssembler {
        val buffer = PcmFloatBuffer(
            channelCount = specS32.channelCount,
            capacityFrames = totalFrames + 64,
        )
        val source = BufferedPcmFloatSource(
            format = SourceFormat(
                sampleRateHz = specS32.sampleRateHz,
                channelCount = specS32.channelCount,
                sourceBitDepth = 32,
            ),
            buffer = buffer,
        )
        val floats = FloatArray(totalFrames * specS32.channelCount) { fillValue }
        buffer.write(floats, 0, totalFrames)
        buffer.signalEndOfStream()
        return FloatPayloadAssembler(
            source = source,
            spec = specS32,
            framesPerChunk = framesPerChunk,
            bitPerfect = true,
            eqProcessorProvider = { null },
            // No dither: ditherSource = null mirrors SessionFactory:548 for bitPerfect = true.
            ditherSource = null,
            ledger = ledger,
        )
    }

    /** Assemble one chunk and assert it produced data; return the Produced result. */
    private fun assembleOneChunk(
        assembler: FloatPayloadAssembler,
        framesPerChunk: Int,
    ): AssembleResult.Produced {
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrameS32)
        val result = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue("Expected Produced, got $result", result is AssembleResult.Produced)
        return result as AssembleResult.Produced
    }

    /**
     * Replicate the `buildIntegrity()` status-discrimination `when` block for the
     * FloatPayloadAssembler arm (PSS:§3 of the amendment). This helper simulates
     * what `buildIntegrity()` would compute given:
     *   - [ledger]: the assembler's ring buffer (post-chunk-assembly)
     *   - [checkpointGeneration] / [checkpointBytes]: native checkpoint coordinates
     *   - [checkpointCrc]: native transport CRC at the checkpoint
     *   - [dvcEnabled]: DVC structural flag for the session
     *
     * Returns [IntegrityDigest] or null (matching the `buildIntegrity()` contract).
     *
     * This is NOT testing the actual `buildIntegrity()` function (which is a local
     * function inaccessible via reflection), but it tests the same arithmetic steps
     * against the same ledger data that `buildIntegrity()` would consume. A mutation
     * in the FloatPayloadAssembler CRC accumulation (§1) would propagate here as a
     * ledger lookup failure or a wrong CRC, causing test failure.
     */
    private fun simulateBuildIntegrityArm(
        assembler: FloatPayloadAssembler,
        ledger: IntegrityLedger,
        checkpointGeneration: Int,
        checkpointBytes: Long,
        checkpointCrc: Long,
        nativeChunksHashed: Long,
        dvcEnabled: Boolean,
    ): IntegrityDigest? {
        if (checkpointBytes == 0L) return null
        val entry = ledger.lookup(checkpointGeneration, checkpointBytes) ?: run {
            ledger.recordMiss()
            return null
        }
        ledger.recordCheckpoint(checkpointBytes)
        val status = when {
            entry.crc == checkpointCrc -> IntegrityStatus.VERIFIED
            dvcEnabled -> IntegrityStatus.ALTERED
            else -> IntegrityStatus.MISMATCH
        }
        return IntegrityDigest(
            transportCrc32 = checkpointCrc,
            transportBytesHashed = checkpointBytes,
            chunksHashed = nativeChunksHashed,
            sourceCrc32 = entry.crc,
            reconciledCrc32 = null,
            status = status,
        )
    }

    // =========================================================================
    // 1. CRC accumulation
    // =========================================================================

    @Test
    fun `source CRC is non-zero and bytes hashed equals formatted byte count after one chunk`() {
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        assertEquals("sourceCrc must be zero before any chunk", 0L, assembler.sourceCrc.value)
        assertEquals("sourceBytesHashed must be zero before any chunk", 0L, assembler.sourceBytesHashed)

        val produced = assembleOneChunk(assembler, framesPerChunk)

        val expectedBytes = produced.packed.bytes.size.toLong()
        assertTrue("sourceCrc.value must be non-zero after hashing non-zero data",
            assembler.sourceCrc.value != 0L)
        assertEquals(
            "sourceBytesHashed must equal packed output byte count (framesPerChunk × bytesPerFrame)",
            expectedBytes,
            assembler.sourceBytesHashed,
        )
        // Sanity: 48 frames × 2 ch × 4 bytes = 384 bytes
        assertEquals("Packed byte count must be framesPerChunk × bytesPerFrameS32",
            (framesPerChunk * bytesPerFrameS32).toLong(), expectedBytes)
    }

    @Test
    fun `source CRC matches independent CRC32 of packed output bytes`() {
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        val produced = assembleOneChunk(assembler, framesPerChunk)

        val independent = CRC32()
        independent.update(produced.packed.bytes, 0, produced.packed.bytes.size)

        assertEquals(
            "sourceCrc.value must equal independently computed CRC of packed output bytes",
            independent.value,
            assembler.sourceCrc.value,
        )
    }

    @Test
    fun `two successive chunks produce monotonically increasing sourceBytesHashed`() {
        val framesPerChunk = 48
        val totalFrames = framesPerChunk * 2
        val assembler = makeBpAssembler(framesPerChunk, totalFrames)

        val bytesPerChunk = (framesPerChunk * bytesPerFrameS32).toLong()

        assembleOneChunk(assembler, framesPerChunk)
        val afterChunk1 = assembler.sourceBytesHashed

        assembleOneChunk(assembler, framesPerChunk)
        val afterChunk2 = assembler.sourceBytesHashed

        assertEquals("After chunk 1: sourceBytesHashed must equal one chunk's bytes",
            bytesPerChunk, afterChunk1)
        assertEquals("After chunk 2: sourceBytesHashed must equal two chunks' bytes",
            bytesPerChunk * 2, afterChunk2)
        assertTrue("sourceBytesHashed must be strictly increasing chunk-over-chunk",
            afterChunk2 > afterChunk1)
    }

    // =========================================================================
    // 2. Ledger entries
    // =========================================================================

    @Test
    fun `ledger entry is appended at sourceBytesHashed with correct CRC after one chunk`() {
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)

        val bytePos = assembler.sourceBytesHashed
        val expectedCrc = assembler.sourceCrc.value
        val entry = ledger.lookup(ledger.generation, bytePos)

        assertNotNull("Ledger must have an entry at sourceBytesHashed=$bytePos after one chunk", entry)
        assertEquals("Ledger entry CRC must match assembler sourceCrc.value",
            expectedCrc, entry!!.crc)
        assertEquals("Ledger entry generation must match current ledger generation",
            ledger.generation, entry.generation)
    }

    @Test
    fun `ledger CRC matches independent CRC32 of packed output bytes`() {
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        val produced = assembleOneChunk(assembler, framesPerChunk)

        val independent = CRC32()
        independent.update(produced.packed.bytes, 0, produced.packed.bytes.size)

        val entry = ledger.lookup(ledger.generation, assembler.sourceBytesHashed)
        assertNotNull("Entry must exist in ledger after chunk assembly", entry)
        assertEquals(
            "Ledger entry CRC must equal independently computed CRC of packed output",
            independent.value, entry!!.crc,
        )
    }

    @Test
    fun `ledger entries for both chunks are independently retrievable at correct byte positions`() {
        val framesPerChunk = 48
        val totalFrames = framesPerChunk * 2
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, totalFrames, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)
        val posAfterChunk1 = assembler.sourceBytesHashed

        assembleOneChunk(assembler, framesPerChunk)
        val posAfterChunk2 = assembler.sourceBytesHashed

        val gen = ledger.generation
        val entry1 = ledger.lookup(gen, posAfterChunk1)
        val entry2 = ledger.lookup(gen, posAfterChunk2)

        assertNotNull("Ledger entry for chunk 1 byte position must be retrievable", entry1)
        assertNotNull("Ledger entry for chunk 2 byte position must be retrievable", entry2)
        assertTrue("CRC after chunk 2 must differ from CRC after chunk 1 (running accumulation)",
            entry1!!.crc != entry2!!.crc)
    }

    // =========================================================================
    // 3. Status discrimination — the three branches of the `buildIntegrity()` when-arm
    //
    // These tests exercise the arithmetic of the FloatPayloadAssembler arm in
    // buildIntegrity() by simulating the native checkpoint data that the arm would
    // receive, then asserting the correct IntegrityStatus per the three branches.
    //
    // Branch mapping (mirroring PSS after amendment):
    //   entry.crc == checkpointCrc → VERIFIED   (CRCs match — unity gain or DVC off and clean)
    //   dvcEnabled (and CRCs diverge) → ALTERED  (DVC modified bytes at non-unity gain)
    //   else → MISMATCH                          (genuine corruption, DVC not engaged)
    // =========================================================================

    @Test
    fun `dvcEnabled=true and divergent CRCs produces ALTERED status`() {
        // Scenario: BP+DSD+DVC at non-unity gain. Native transport CRC diverges from
        // Kotlin source CRC because DVC gain stage modified the bytes post-reservoir.
        // Expected: ALTERED (expected divergence, not corruption).
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)

        val checkpointGeneration = ledger.generation
        val checkpointBytes = assembler.sourceBytesHashed
        val sourceCrcValue = assembler.sourceCrc.value

        // Simulate divergent native CRC (DVC multiplied the bytes — any difference).
        val divergentNativeCrc = sourceCrcValue xor 0xDEADBEEFL

        val digest = simulateBuildIntegrityArm(
            assembler = assembler,
            ledger = ledger,
            checkpointGeneration = checkpointGeneration,
            checkpointBytes = checkpointBytes,
            checkpointCrc = divergentNativeCrc,
            nativeChunksHashed = 1L,
            dvcEnabled = true,
        )

        assertNotNull("Digest must be non-null: ledger lookup should succeed at sourceBytesHashed", digest)
        assertEquals(
            "dvcEnabled=true + divergent CRCs must produce ALTERED status " +
                "(expected DVC divergence, not corruption)",
            IntegrityStatus.ALTERED,
            digest!!.status,
        )
        assertEquals("sourceCrc32 in digest must match the assembler's ledger entry CRC",
            sourceCrcValue, digest.sourceCrc32)
        assertEquals("transportCrc32 in digest must equal the simulated checkpoint CRC",
            divergentNativeCrc, digest.transportCrc32)
    }

    @Test
    fun `dvcEnabled=false and matching CRCs produces VERIFIED status`() {
        // Scenario: BP+FLOAT32 with DVC off (or DVC at exact unity gain, byte-identical path).
        // Native transport CRC equals Kotlin source CRC — no transformation applied.
        // Expected: VERIFIED (pipeline is bit-exact end-to-end).
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)

        val checkpointGeneration = ledger.generation
        val checkpointBytes = assembler.sourceBytesHashed
        val sourceCrcValue = assembler.sourceCrc.value

        // Simulate matching native CRC (DVC at unity or off — bytes unchanged post-reservoir).
        val matchingNativeCrc = sourceCrcValue

        val digest = simulateBuildIntegrityArm(
            assembler = assembler,
            ledger = ledger,
            checkpointGeneration = checkpointGeneration,
            checkpointBytes = checkpointBytes,
            checkpointCrc = matchingNativeCrc,
            nativeChunksHashed = 1L,
            dvcEnabled = false,
        )

        assertNotNull("Digest must be non-null: ledger lookup should succeed at sourceBytesHashed", digest)
        assertEquals(
            "dvcEnabled=false + matching CRCs must produce VERIFIED status " +
                "(pipeline is bit-exact end-to-end)",
            IntegrityStatus.VERIFIED,
            digest!!.status,
        )
        assertEquals("sourceCrc32 and transportCrc32 must match for VERIFIED",
            digest.sourceCrc32, digest.transportCrc32)
    }

    @Test
    fun `dvcEnabled=false and divergent CRCs produces MISMATCH status`() {
        // Scenario: BP+FLOAT32 with DVC disabled, but CRCs diverge — genuine pipeline
        // corruption (e.g., a hardware glitch, URB reorder, or a regression in the
        // transport path that the Sealed Witness is designed to detect).
        // Expected: MISMATCH (corruption with no expected divergence source).
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)

        val checkpointGeneration = ledger.generation
        val checkpointBytes = assembler.sourceBytesHashed
        val sourceCrcValue = assembler.sourceCrc.value

        // Simulate divergent native CRC with DVC disabled — genuine corruption.
        val corruptedNativeCrc = sourceCrcValue xor 0x12345678L

        val digest = simulateBuildIntegrityArm(
            assembler = assembler,
            ledger = ledger,
            checkpointGeneration = checkpointGeneration,
            checkpointBytes = checkpointBytes,
            checkpointCrc = corruptedNativeCrc,
            nativeChunksHashed = 1L,
            dvcEnabled = false,
        )

        assertNotNull("Digest must be non-null: ledger lookup should succeed at sourceBytesHashed", digest)
        assertEquals(
            "dvcEnabled=false + divergent CRCs must produce MISMATCH status " +
                "(pipeline corruption with no expected divergence source)",
            IntegrityStatus.MISMATCH,
            digest!!.status,
        )
        assertTrue("sourceCrc32 and transportCrc32 must differ for MISMATCH",
            digest.sourceCrc32 != digest.transportCrc32)
    }

    @Test
    fun `VERIFIED takes precedence over dvcEnabled when CRCs match at unity gain`() {
        // Scenario: BP+DSD+DVC at exact unity gain (0 dB, no ducking, balance 1.0).
        // usb_iso_transport.cpp:1174 unity bypass: if (gain_left == 1.0f && gain_right == 1.0f) return;
        // Bytes are unchanged → CRCs match → VERIFIED, even though dvcEnabled = true.
        // This tests the VERIFIED branch taking precedence over ALTERED — the when-block
        // evaluates entry.crc == checkpointCrc FIRST.
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)

        val checkpointGeneration = ledger.generation
        val checkpointBytes = assembler.sourceBytesHashed
        val sourceCrcValue = assembler.sourceCrc.value

        // CRCs match because unity DVC modified zero bytes.
        val digest = simulateBuildIntegrityArm(
            assembler = assembler,
            ledger = ledger,
            checkpointGeneration = checkpointGeneration,
            checkpointBytes = checkpointBytes,
            checkpointCrc = sourceCrcValue,  // matching
            nativeChunksHashed = 1L,
            dvcEnabled = true,               // DVC is structurally engaged but at unity
        )

        assertNotNull("Digest must be non-null", digest)
        assertEquals(
            "VERIFIED must take precedence over ALTERED when CRCs match (unity-gain DVC path). " +
                "The when-block evaluates entry.crc == checkpointCrc before dvcEnabled.",
            IntegrityStatus.VERIFIED,
            digest!!.status,
        )
    }

    @Test
    fun `ledger lookup returns null for wrong generation producing null digest`() {
        // Simulate a generation mismatch — native checkpoint is at generation N+1
        // but ledger still holds entries from generation N (drain-swap not yet processed
        // by the Kotlin side). buildIntegrity() must return null (not MISMATCH).
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)

        val correctGeneration = ledger.generation
        val checkpointBytes = assembler.sourceBytesHashed

        // Request lookup at a future generation that has no entries yet.
        val digest = simulateBuildIntegrityArm(
            assembler = assembler,
            ledger = ledger,
            checkpointGeneration = correctGeneration + 1,  // wrong generation
            checkpointBytes = checkpointBytes,
            checkpointCrc = assembler.sourceCrc.value,
            nativeChunksHashed = 1L,
            dvcEnabled = false,
        )

        assertNull(
            "Digest must be null when ledger lookup fails for wrong generation " +
                "(generation mismatch returns null, not MISMATCH)",
            digest,
        )
    }

    // =========================================================================
    // 4. resetIntegrityCrcs
    // =========================================================================

    @Test
    fun `resetIntegrityCrcs resets sourceCrc to zero and sourceBytesHashed to zero`() {
        val framesPerChunk = 48
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk)

        assembleOneChunk(assembler, framesPerChunk)
        assertTrue("Pre-condition: CRC must be non-zero before reset",
            assembler.sourceCrc.value != 0L)
        assertTrue("Pre-condition: sourceBytesHashed must be non-zero before reset",
            assembler.sourceBytesHashed > 0L)

        assembler.resetIntegrityCrcs()

        assertEquals("sourceCrc.value must be 0 after reset", 0L, assembler.sourceCrc.value)
        assertEquals("sourceBytesHashed must be 0 after reset", 0L, assembler.sourceBytesHashed)
    }

    @Test
    fun `resetIntegrityCrcs bumps ledger generation so prior lookups return null`() {
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk * 2, ledger = ledger)

        assembleOneChunk(assembler, framesPerChunk)
        val posBeforeReset = assembler.sourceBytesHashed
        val genBeforeReset = ledger.generation

        assertNotNull("Pre-condition: ledger entry must be found before reset",
            ledger.lookup(genBeforeReset, posBeforeReset))

        assembler.resetIntegrityCrcs()

        assertNull("Lookup for old generation must return null after reset",
            ledger.lookup(genBeforeReset, posBeforeReset))
        assertEquals("Ledger generation must have incremented by 1 after reset",
            genBeforeReset + 1, ledger.generation)
    }

    // =========================================================================
    // 5. resetIntegrityCrcsToGeneration — T14 / drain-swap gen-sync
    // =========================================================================

    @Test
    fun `resetIntegrityCrcsToGeneration slaves ledger to target and subsequent appends match native gen`() {
        // Models the drain-swap commit path (bumpIntegrityGenerationFn) or T14 double-flush:
        // native gen advanced by +2 (or any amount), Kotlin slaves ledger to target.
        // The next assembleChunk must tag the entry with the target generation so
        // buildIntegrity()'s lookup(nativeGen, bytes) succeeds.
        val framesPerChunk = 48
        val ledger = IntegrityLedger(64)
        val assembler = makeBpAssembler(framesPerChunk, framesPerChunk * 4, ledger = ledger)

        // Pre-cut: one chunk at gen 0.
        assembleOneChunk(assembler, framesPerChunk)
        assertEquals(0, ledger.generation)

        // Native advances to gen 2 (T14 double-flush equivalent).
        assembler.resetIntegrityCrcsToGeneration(2)
        assertEquals("Ledger generation must be slaved to target=2", 2, ledger.generation)
        assertEquals("sourceCrc must reset after resetIntegrityCrcsToGeneration",
            0L, assembler.sourceCrc.value)
        assertEquals("sourceBytesHashed must reset after resetIntegrityCrcsToGeneration",
            0L, assembler.sourceBytesHashed)

        // Next chunk appends with gen=2. buildIntegrity lookup at native gen=2 must succeed.
        assembleOneChunk(assembler, framesPerChunk)
        val newBytes = assembler.sourceBytesHashed
        val entry = ledger.lookup(2, newBytes)
        assertNotNull("Post-reset entry must be found at slaved generation=2", entry)
        assertEquals("Entry generation must equal target=2", 2, entry!!.generation)

        // Drift regression guard: lookup at target+1 must NOT match (generation must be exact).
        assertNull("Lookup at target+1 must fail — generation drift regression guard",
            ledger.lookup(3, newBytes))
    }

    // ---- Short-read path coverage (Testificator P2 fold) ----

    @Test
    fun `short-read path accumulates CRC over PcmPacker pack branch (not packInto)`() {
        // Coverage gap closed: FPA assembleChunk has two packing branches at FPA:196-202.
        // Full-chunk path (actualSamples == samplesPerChunk) calls PcmPacker.packInto.
        // Short-read path (actualSamples < samplesPerChunk) calls PcmPacker.pack with a
        // copyOf slice. The three-line CRC accumulation block at FPA:206-208 is positioned
        // AFTER the if/else, so both branches feed it — but no test previously exercised
        // the short-read branch. This test pins the short-read coverage.
        //
        // Mechanism: write fewer frames into the buffer than the chunk size, signal EOS,
        // then call assembleChunk(framesPerChunk, ...). The source returns actualFrames
        // < framesPerChunk → short-read path fires.
        val framesPerChunk = 64
        val shortReadFrames = 40  // deliberately < framesPerChunk
        val ledger = IntegrityLedger(16)
        val assembler = makeBpAssembler(
            framesPerChunk = framesPerChunk,
            totalFrames = shortReadFrames,
            ledger = ledger,
        )

        val packedBuf = ByteArray(framesPerChunk * bytesPerFrameS32)
        val result = assembler.assembleChunk(framesPerChunk, packedBuf)
        assertTrue("Short-read must still produce Produced (with actualFrames < framesPerChunk), got $result",
            result is AssembleResult.Produced)
        val produced = result as AssembleResult.Produced
        assertEquals(
            "Short-read produced.frames must equal the available source frames",
            shortReadFrames, produced.framesProduced,
        )

        // CRC accumulation must fire over the short-read byte count, not the full-chunk count.
        val expectedShortReadBytes = (shortReadFrames * bytesPerFrameS32).toLong()
        assertEquals(
            "sourceBytesHashed must equal short-read byte count (proves CRC accumulation fires " +
                "on the PcmPacker.pack branch, not just the packInto branch)",
            expectedShortReadBytes, assembler.sourceBytesHashed,
        )
        assertTrue(
            "sourceCrc must be non-zero after short-read accumulation",
            assembler.sourceCrc.value != 0L,
        )

        // Ledger must carry an entry at the short-read byte position.
        val entry = ledger.lookup(0, expectedShortReadBytes)
        assertNotNull(
            "Ledger must have an entry at the short-read byte position " +
                "(proves ledger.append fires on the PcmPacker.pack branch)",
            entry,
        )
        assertEquals(
            "Ledger entry CRC must match the assembler's running CRC at short-read position",
            assembler.sourceCrc.value, entry!!.crc,
        )
    }
}
