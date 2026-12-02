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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class DffContainerParserTest {

    @Test
    fun `parse -- minimal synthetic DSD64 stereo DFF`() {
        val dff = buildSyntheticDff(channelCount = 2, sampleRateHz = 2_822_400, dsdDataSize = 8192L)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals(2, meta.channelCount)
        assertEquals(2_822_400L, meta.sampleRateHz)
        assertEquals(DsdRate.DSD64, meta.dsdRate)
        assertEquals("DSD ", meta.compressionType)
        assertEquals(8192L, meta.dataSize)
        // sampleCountPerChannel = dataSize * 8 / channelCount = 8192 * 8 / 2 = 32768
        assertEquals(32768L, meta.sampleCountPerChannel)
        assert(meta.durationMs > 0) { "Duration should be positive" }
    }

    @Test
    fun `parse -- DSD128 6-channel DFF`() {
        val dff = buildSyntheticDff(channelCount = 6, sampleRateHz = 5_644_800, dsdDataSize = 24576L)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals(6, meta.channelCount)
        assertEquals(DsdRate.DSD128, meta.dsdRate)
        // sampleCountPerChannel = 24576 * 8 / 6 = 32768
        assertEquals(32768L, meta.sampleCountPerChannel)
    }

    @Test(expected = DffParseException::class)
    fun `parse -- rejects non-DFF file`() {
        val garbage = ByteArray(128) { 0xFF.toByte() }
        DffContainerParser.parse(ByteArrayInputStream(garbage), garbage.size.toLong())
    }

    @Test(expected = DffParseException::class)
    fun `parse -- rejects truncated file`() {
        DffContainerParser.parse(ByteArrayInputStream(ByteArray(10)), 10L)
    }

    @Test(expected = DffParseException::class)
    fun `parse -- rejects wrong form type`() {
        val dff = buildSyntheticDff()
        // Corrupt form type at offset 12
        dff[12] = 'X'.code.toByte()
        DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
    }

    // ---- DST compression type detection (WL-18) ----

    @Test
    fun `parse -- uncompressed DFF has compressionType DSD `() {
        val dff = buildSyntheticDff(compressionType = "DSD ")
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals("DSD ", meta.compressionType)
    }

    @Test(expected = DffParseException::class)
    fun `parse -- DST-compressed DFF without FRTE chunk is rejected as malformed`() {
        // Main's parser hardening (DffContainerParser:670-674) rejects the CMPR=DST +
        // DSD-data-chunk + no-FRTE shape as malformed: CMPR='DST' implies a DST frame
        // chunk must accompany. SNC's original test assumed caller-level rejection
        // (WL-18 at QueueEventBridge); main's doctrine moves the gate to the parser.
        // Confirms the parser-layer rejection holds for the SNC-synthesised DST file.
        val dff = buildSyntheticDff(compressionType = "DST ")
        DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
    }

    @Test
    fun `parse -- unknown compression type is preserved as-is`() {
        // Defensive: any unrecognized 4-char CMPR value is preserved verbatim.
        val dff = buildSyntheticDff(compressionType = "FOO ")
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals("FOO ", meta.compressionType)
    }

    @Test(expected = DffParseException::class)
    fun `parse -- DST CMPR with DSD body chunk is rejected (caller-level WL-18 moved to parser)`() {
        // Doctrinal evolution: SNC's WL-18 placed the DST rejection at the caller layer
        // (the retired QueueEventBridge::parseDsdStreamFromStream, removed at Rite of the
        // Doubted Tongue G2B). Main's DffContainerParser-side
        // hardening now rejects the malformed CMPR=DST + DSD-body shape unconditionally
        // (DffContainerParser:670-674), moving the gate up to the parser. Confirms the
        // synthesized file is rejected as malformed even with otherwise-valid PROP data.
        val dff = buildSyntheticDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            dsdDataSize = 4096L,
            compressionType = "DST ",
        )
        DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
    }

    // ---- Synthetic DFF builder (big-endian IFF) ----

    private fun buildSyntheticDff(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        dsdDataSize: Long = 8192L,
        compressionType: String = "DSD ",
    ): ByteArray {
        require(compressionType.length == 4) { "compressionType must be exactly 4 chars: '$compressionType'" }
        val out = ByteArrayOutputStream()

        // Build PROP chunk content
        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray()) // property type

        // FS sub-chunk: "FS  " + size(8) + sampleRate(4)
        propContent.write("FS  ".toByteArray())
        propContent.write(beBytes8(4L))
        propContent.write(beBytes4(sampleRateHz.toInt()))

        // CHNL sub-chunk: "CHNL" + size(8) + numChannels(2) + channel IDs
        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        // Write dummy channel IDs (4 bytes each)
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray())
        propContent.write(beBytes8(chnlBytes.size.toLong()))
        propContent.write(chnlBytes)

        // CMPR sub-chunk: "CMPR" + size(8) + compressionType(4) + count(1) + name
        val cmprName = if (compressionType == "DSD ") "not compressed" else "DST Compressed Audio"
        val cmprPayload = compressionType.toByteArray(Charsets.US_ASCII) + byteArrayOf(cmprName.length.toByte()) + cmprName.toByteArray()
        propContent.write("CMPR".toByteArray())
        propContent.write(beBytes8(cmprPayload.size.toLong()))
        propContent.write(cmprPayload)
        // Pad to even
        if (cmprPayload.size % 2 != 0) propContent.write(0)

        val propBytes = propContent.toByteArray()

        // Build DSD data chunk
        val dsdDataChunkHeader = ByteArrayOutputStream()
        dsdDataChunkHeader.write("DSD ".toByteArray())
        dsdDataChunkHeader.write(beBytes8(dsdDataSize))

        // Compute total form data size
        // PROP chunk: 12 (header) + propBytes.size
        // DSD data chunk: 12 (header) + dsdDataSize
        val totalFormData = (12L + propBytes.size) + (12L + dsdDataSize) + 4 // +4 for DSD form type

        // FRM8 header
        out.write("FRM8".toByteArray())
        out.write(beBytes8(totalFormData))
        out.write("DSD ".toByteArray())

        // PROP chunk
        out.write("PROP".toByteArray())
        out.write(beBytes8(propBytes.size.toLong()))
        out.write(propBytes)

        // DSD data chunk
        out.write(dsdDataChunkHeader.toByteArray())
        out.write(ByteArray(dsdDataSize.toInt())) // zero DSD data

        return out.toByteArray()
    }

    private fun beBytes8(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array()

    private fun beBytes4(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array()

    // ============================================================================
    // G1 — Crusade of the DST-Compressed Source — DST Frame Recognition tests.
    // ============================================================================

    // ---- Synthetic DST tests ----

    @Test
    fun `parse -- DST DFF surfaces FRTE fields, duration, and DST compressionType`() {
        val dff = buildSyntheticDstDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 8623L,
            frameRate = 75,
            dstPayloadSize = 256L,
        )
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals("DST ", meta.compressionType)
        assertEquals(2_822_400L, meta.sampleRateHz)
        assertEquals(2, meta.channelCount)
        assertEquals(8623L, meta.numFrames)
        assertEquals(75, meta.frameRate)
        // duration = numFrames * 1000 / frameRate = 8623 * 1000 / 75 = 114_973 ms
        assertEquals(114_973L, meta.durationMs)
        assertNotNull(meta.dsdRate)
    }

    @Test
    fun `parse -- DST DFF admitted unconditionally (Crusade G4 metadataOnly retired)`() {
        // Crusade of the DST-Compressed Source G4 retired the metadataOnly parameter.
        // DST DFFs now flow through the parser unconditionally; the compressionType
        // discriminator + chooseDsdByteSource exhaustive when route to the native decoder.
        val dff = buildSyntheticDstDff(numFrames = 100L, frameRate = 75)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals("DST ", meta.compressionType)
        assertEquals(100L, meta.numFrames)
    }

    @Test
    fun `parse -- DSD-uncompressed DFF leaves numFrames and frameRate null`() {
        val dff = buildSyntheticDff(channelCount = 2, sampleRateHz = 2_822_400, dsdDataSize = 8192L)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals("DSD ", meta.compressionType)
        assertNull("numFrames must be null on uncompressed DSD input", meta.numFrames)
        assertNull("frameRate must be null on uncompressed DSD input", meta.frameRate)
    }

    @Test
    fun `parse -- FRTE numFrames=0 rejected`() {
        val dff = buildSyntheticDstDff(numFrames = 0L, frameRate = 75)
        assertThrowsWithMessage(dff, "numFrames is 0")
    }

    @Test
    fun `parse -- FRTE frameRate=0 rejected`() {
        val dff = buildSyntheticDstDff(numFrames = 100L, frameRate = 0)
        assertThrowsWithMessage(dff, "frameRate is 0")
    }

    @Test
    fun `parse -- FRTE chunkSize not equal to 6 rejected`() {
        val dff = buildSyntheticDstDff(numFrames = 100L, frameRate = 75, frteSizeOverride = 8L)
        assertThrowsWithMessage(dff, "FRTE: chunkSize=8")
    }

    @Test
    fun `parse -- FRTE not first sub-chunk of DST rejected`() {
        val dff = buildSyntheticDstDff(numFrames = 100L, frameRate = 75, putBogusBeforeFrte = true)
        assertThrowsWithMessage(dff, "first sub-chunk is")
    }

    @Test
    fun `parse -- DST body too small to contain FRTE rejected`() {
        val dff = buildSyntheticDstDff(numFrames = 100L, frameRate = 75, dstBodyTruncatedToBytes = 8L)
        assertThrowsWithMessage(dff, "too small to contain FRTE")
    }

    @Test
    fun `parse -- branched error -- CMPR=DST with no DST chunk reports DST branch`() {
        // PROP-only DFF (no top-level DST or DSD data chunk) with CMPR='DST '.
        // Exercises the "Missing DST data chunk (CMPR declared DST compression)" branched error.
        val minimal = buildSyntheticPropOnlyDff(compressionType = "DST ")
        assertThrowsWithMessage(minimal, "Missing DST data chunk")
    }

    @Test
    fun `parse -- branched error -- DSD CMPR + no data chunk reports DSD branch`() {
        // Build a DFF with PROP but no DSD data chunk.
        val dff = buildSyntheticDff(channelCount = 2, sampleRateHz = 2_822_400L, dsdDataSize = 8192L)
        // Truncate before data chunk by rewriting FRM8 formDataSize to PROP-only.
        // Easier: strip the trailing data chunk by truncating the byte array.
        // Locate "DSD " chunk header after position 16 *that is at a chunk boundary*.
        // We know layout: FRM8(16) + PROP-header(12) + propBytes + DSD-header(12) + payload.
        // Simpler: re-build minimal DFF with FS+CHNL+CMPR but no data chunk.
        val minimal = buildSyntheticPropOnlyDff(compressionType = "DSD ")
        assertThrowsWithMessage(minimal, "Missing DSD data chunk")
    }

    @Test
    fun `parse -- FRTE-after-malformed-chunk -- DST body starting with non-FRTE rejected`() {
        // Same as FRTE-not-first but exercises an alternate malformed-chunk preface.
        val dff = buildSyntheticDstDff(
            numFrames = 100L,
            frameRate = 75,
            putBogusBeforeFrte = true,
            bogusChunkId = "XXXX",
        )
        assertThrowsWithMessage(dff, "first sub-chunk is 'XXXX'")
    }

    // ============================================================================
    // G1 post-audit closures (Logis P2 + Errant P1×2 + P2×2).
    // ============================================================================

    @Test
    fun `parse -- DST chunk smaller than FRTE-minimum (12 lte chunkSize lt 18) throws DffParseException`() {
        // Logis P2 — the earlier `chunkSize >= 12L` guard was too loose: a DST chunk
        // with 12 <= chunkSize < 18 (FRTE header 12 + body 6 = 18 minimum) passed the
        // gate, then leaked a raw IOException from readExact against an under-sized body.
        for (truncated in longArrayOf(12L, 14L, 17L)) {
            val dff = buildSyntheticDstDff(
                numFrames = 100L,
                frameRate = 75,
                dstBodyTruncatedToBytes = truncated,
            )
            try {
                DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
                fail("Expected DffParseException for DST chunkSize=$truncated but parse succeeded")
            } catch (e: DffParseException) {
                assertTrue(
                    "Expected 'too small to contain FRTE' for chunkSize=$truncated but was: '${e.message}'",
                    (e.message ?: "").contains("too small to contain FRTE"),
                )
            }
        }
    }

    @Test
    fun `parse -- CMPR=DST + DSD-body conflict throws truth-bearing CMPR-data chunk mismatch`() {
        // Errant P1-1 — when CMPR declares 'DST ' but the data chunk observed is a 'DSD '
        // chunk (uncompressed body), the parser must name the conflict directly rather
        // than fall through to the generic "no FRTE Frame Information was parsed" message.
        val dff = buildSyntheticCmprDstWithDsdBody()
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException for CMPR=DST + DSD-body conflict but parse succeeded")
        } catch (e: DffParseException) {
            assertTrue(
                "Expected CMPR/data chunk type mismatch message but was: '${e.message}'",
                (e.message ?: "").contains("CMPR='DST '") &&
                    (e.message ?: "").contains("uncompressed DSD data chunk") &&
                    (e.message ?: "").contains("CMPR/data chunk type mismatch"),
            )
        }
    }

    @Test
    fun `parse -- chunk reordering DST-before-PROP succeeds`() {
        // Errant P1-2 — DSDIFF §3 does not pin top-level chunk order. The parser already
        // handles arbitrary ordering correctly because compressionType is post-walk-checked;
        // this test pins the regression contract.
        val dff = buildSyntheticDstDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 8623L,
            frameRate = 75,
            dstPayloadSize = 64L,
            dstBeforeProp = true,
        )
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals("DST ", meta.compressionType)
        assertEquals(8623L, meta.numFrames)
        assertEquals(75, meta.frameRate)
        assertEquals(114_973L, meta.durationMs)
    }

    // Crusade of the DST-Compressed Source G4 retired the `metadataOnly` parameter,
    // so the "metadataOnly=false still throws" probe-safety test is no longer applicable —
    // the unified parser path now admits DST DFFs unconditionally and routing safety is
    // enforced by `chooseDsdByteSource`'s exhaustive `when`. (See companion success test
    // above for the regression contract on the chunk-reordering shape.)

    @Test
    fun `parse -- top-level stray FRTE chunk rejected`() {
        // Errant P2-1 — FRTE may only appear as the first sub-chunk inside DST. A stray
        // FRTE at the top level indicates encoder bug or corruption and must be rejected
        // rather than silently swallowed by the unknown-chunk skip branch.
        val dff = buildSyntheticDffWithStrayTopLevelFrte()
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException for stray top-level FRTE but parse succeeded")
        } catch (e: DffParseException) {
            assertTrue(
                "Expected top-level FRTE rejection message but was: '${e.message}'",
                (e.message ?: "").contains("FRTE chunk found at DSDIFF top level"),
            )
        }
    }

    @Test
    fun `parse -- CMPR with non-printable-ASCII bytes rejected`() {
        // Errant P2-2 / Charter B2 — CMPR compressionType must be 4-character printable ASCII.
        val dff = buildSyntheticDff(channelCount = 2, sampleRateHz = 2_822_400, dsdDataSize = 8192L)
        // Locate the CMPR sub-chunk inside PROP and overwrite the 4-byte compressionType
        // with non-printable bytes (0x00 0x01 0x02 0x03).
        val cmprIdx = indexOfBytes(dff, "CMPR".toByteArray(), 0)
        assertTrue("CMPR sub-chunk must be present in fixture", cmprIdx >= 0)
        // After "CMPR" (4) + size (8) = 12 bytes, the first 4 bytes of the payload are the
        // compressionType field that we are corrupting.
        val payloadStart = cmprIdx + 12
        dff[payloadStart] = 0x00
        dff[payloadStart + 1] = 0x01
        dff[payloadStart + 2] = 0x02
        dff[payloadStart + 3] = 0x03
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException for non-printable CMPR bytes but parse succeeded")
        } catch (e: DffParseException) {
            assertTrue(
                "Expected printable-ASCII rejection message but was: '${e.message}'",
                (e.message ?: "").contains("CMPR declared invalid compression type") &&
                    (e.message ?: "").contains("printable ASCII"),
            )
        }
    }

    // ============================================================================
    // G1 closure round 2 (Errant E2-P1-NEW + E2 CMPR length-byte).
    // ============================================================================

    @Test
    fun `parse -- BOTH top-level DSD and DST data chunks rejected as dual-chunk malformed`() {
        // Errant E2-P1-NEW — a malformed file containing BOTH a top-level DST chunk
        // (FRTE-populated, so numFrames != null) AND a top-level DSD data chunk passed
        // the prior consistency check silently because the existing branch only fires
        // when numFrames == null. Without the symmetric tracker, dataOffset/dataSize
        // would be silently overwritten by whichever chunk parsed last.
        // CMPR='DST ' here mirrors the "compressed but encoder also wrote a DSD body" shape.
        val dff = buildSyntheticDualChunkDff(cmprValue = "DST ", dstFirst = false)
        assertDualChunkRejected(dff)

        // Inverse chunk order: DST emitted before DSD — same rejection must fire.
        val dffReversed = buildSyntheticDualChunkDff(cmprValue = "DST ", dstFirst = true)
        assertDualChunkRejected(dffReversed)
    }

    @Test
    fun `parse -- CMPR=DSD with stray top-level DST chunk also rejected as dual-chunk malformed`() {
        // Errant E2-P1-NEW — encoder-confusion case: CMPR declares uncompressed DSD, but
        // the file also carries a top-level DST chunk alongside the DSD body. The symmetric
        // dual-chunk check must reject regardless of CMPR declaration.
        val dff = buildSyntheticDualChunkDff(cmprValue = "DSD ", dstFirst = false)
        assertDualChunkRejected(dff)

        val dffReversed = buildSyntheticDualChunkDff(cmprValue = "DSD ", dstFirst = true)
        assertDualChunkRejected(dffReversed)
    }

    private fun assertDualChunkRejected(dff: ByteArray) {
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException for DSDIFF carrying both DSD and DST data chunks")
        } catch (e: DffParseException) {
            assertTrue(
                "Expected dual-chunk malformed message but was: '${e.message}'",
                (e.message ?: "").contains("BOTH top-level DSD and DST data chunks") &&
                    (e.message ?: "").contains("exactly one of DSD or DST"),
            )
        }
    }

    @Test
    fun `parse -- CMPR compressionName length byte exceeding payload rejected`() {
        // Errant E2 / Charter B2 — CMPR sub-chunk subSize=6: 4 bytes compressionType +
        // 1 byte compressionNameLength + 0 bytes for the name. A length byte declaring
        // 255 against 1 available byte indicates encoder corruption; reject loudly.
        val dff = buildSyntheticCmprWithLengthByte(subSize = 6, lengthByte = 255)
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException for CMPR length byte exceeding payload")
        } catch (e: DffParseException) {
            assertTrue(
                "Expected CMPR length-byte rejection but was: '${e.message}'",
                (e.message ?: "").contains("CMPR compressionName length byte") &&
                    (e.message ?: "").contains("CMPR chunk malformed"),
            )
        }
    }

    // ---- Synthetic builders for post-audit tests ----

    /** Build a DFF with CMPR='DST ' inside PROP but a top-level DSD (uncompressed) data chunk. */
    private fun buildSyntheticCmprDstWithDsdBody(): ByteArray {
        val channelCount = 2
        val sampleRateHz = 2_822_400L
        val dsdDataSize = 1024L

        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray()); propContent.write(beBytes8(4L)); propContent.write(beBytes4(sampleRateHz.toInt()))
        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray()); propContent.write(beBytes8(chnlBytes.size.toLong())); propContent.write(chnlBytes)
        // CMPR declares DST but the data chunk below will be DSD — the conflict shape.
        val cmprPayload = "DST ".toByteArray() + byteArrayOf(11) + "DST encoded".toByteArray()
        propContent.write("CMPR".toByteArray()); propContent.write(beBytes8(cmprPayload.size.toLong())); propContent.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) propContent.write(0)
        val propBytes = propContent.toByteArray()

        val totalFormData = (12L + propBytes.size) + (12L + dsdDataSize) + 4L
        val out = ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        // Uncompressed DSD data chunk (conflicts with CMPR='DST ').
        out.write("DSD ".toByteArray()); out.write(beBytes8(dsdDataSize)); out.write(ByteArray(dsdDataSize.toInt()))
        return out.toByteArray()
    }

    /**
     * Build a DFF carrying BOTH a top-level DSD data chunk AND a top-level DST chunk.
     * [cmprValue] sets the CMPR-declared compressionType ("DSD " or "DST "). [dstFirst]
     * toggles emission order between PROP and the two data chunks.
     *
     * Used by Errant E2-P1-NEW tests for the symmetric dual-chunk rejection.
     */
    private fun buildSyntheticDualChunkDff(cmprValue: String, dstFirst: Boolean): ByteArray {
        val channelCount = 2
        val sampleRateHz = 2_822_400L
        val dsdDataSize = 256L
        val numFrames = 100L
        val frameRate = 75

        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray()); propContent.write(beBytes8(4L)); propContent.write(beBytes4(sampleRateHz.toInt()))
        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray()); propContent.write(beBytes8(chnlBytes.size.toLong())); propContent.write(chnlBytes)
        val cmprPayload = cmprValue.toByteArray() + byteArrayOf(8) + "compress".toByteArray()
        propContent.write("CMPR".toByteArray()); propContent.write(beBytes8(cmprPayload.size.toLong())); propContent.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) propContent.write(0)
        val propBytes = propContent.toByteArray()

        // DST body: FRTE + bogus tail (small payload).
        val dstBody = ByteArrayOutputStream()
        dstBody.write("FRTE".toByteArray()); dstBody.write(beBytes8(6L))
        dstBody.write(beBytes4(numFrames.toInt())); dstBody.write(beBytes2(frameRate))
        dstBody.write(ByteArray(32) { 0x42 })
        val dstBytes = dstBody.toByteArray()

        val propChunkSize = 12L + propBytes.size
        val dsdChunkSize = 12L + dsdDataSize
        val dstChunkSize = 12L + dstBytes.size
        val totalFormData = propChunkSize + dsdChunkSize + dstChunkSize + 4L

        val out = ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        if (dstFirst) {
            out.write("DST ".toByteArray()); out.write(beBytes8(dstBytes.size.toLong())); out.write(dstBytes)
            out.write("DSD ".toByteArray()); out.write(beBytes8(dsdDataSize)); out.write(ByteArray(dsdDataSize.toInt()))
        } else {
            out.write("DSD ".toByteArray()); out.write(beBytes8(dsdDataSize)); out.write(ByteArray(dsdDataSize.toInt()))
            out.write("DST ".toByteArray()); out.write(beBytes8(dstBytes.size.toLong())); out.write(dstBytes)
        }
        return out.toByteArray()
    }

    /**
     * Build a DFF with a CMPR sub-chunk of declared [subSize] whose 5th payload byte is the
     * Pascal-string-style compressionName length count set to [lengthByte] (0..255). Used
     * by the Errant E2 CMPR length-byte validation test. The CMPR payload is padded out to
     * exactly [subSize] bytes (zero-filled after the length byte).
     */
    private fun buildSyntheticCmprWithLengthByte(subSize: Long, lengthByte: Int): ByteArray {
        require(subSize >= 5L) { "subSize must be >= 5 to fit compressionType + length byte" }
        val channelCount = 2
        val sampleRateHz = 2_822_400L
        val dsdDataSize = 1024L

        val cmprPayload = ByteArray(subSize.toInt())
        // compressionType: "DSD " — printable ASCII, validates cleanly.
        "DSD ".toByteArray().copyInto(cmprPayload, 0)
        cmprPayload[4] = (lengthByte and 0xFF).toByte()
        // bytes 5..subSize-1 are zero-filled (would be the compressionName body if length permitted).

        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray()); propContent.write(beBytes8(4L)); propContent.write(beBytes4(sampleRateHz.toInt()))
        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray()); propContent.write(beBytes8(chnlBytes.size.toLong())); propContent.write(chnlBytes)
        propContent.write("CMPR".toByteArray()); propContent.write(beBytes8(subSize)); propContent.write(cmprPayload)
        if (subSize % 2L != 0L) propContent.write(0)
        val propBytes = propContent.toByteArray()

        val totalFormData = (12L + propBytes.size) + (12L + dsdDataSize) + 4L
        val out = ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        out.write("DSD ".toByteArray()); out.write(beBytes8(dsdDataSize)); out.write(ByteArray(dsdDataSize.toInt()))
        return out.toByteArray()
    }

    /** Build a DFF with a stray FRTE chunk at the top level (should never legally appear there). */
    private fun buildSyntheticDffWithStrayTopLevelFrte(): ByteArray {
        val channelCount = 2
        val sampleRateHz = 2_822_400L

        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray()); propContent.write(beBytes8(4L)); propContent.write(beBytes4(sampleRateHz.toInt()))
        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray()); propContent.write(beBytes8(chnlBytes.size.toLong())); propContent.write(chnlBytes)
        val cmprPayload = "DSD ".toByteArray() + byteArrayOf(14) + "not compressed".toByteArray()
        propContent.write("CMPR".toByteArray()); propContent.write(beBytes8(cmprPayload.size.toLong())); propContent.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) propContent.write(0)
        val propBytes = propContent.toByteArray()

        // FRTE at top level: 12-byte header + 6-byte body.
        val frteOnWire = 12L + 6L
        val totalFormData = (12L + propBytes.size) + frteOnWire + 4L
        val out = ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        // Stray top-level FRTE.
        out.write("FRTE".toByteArray()); out.write(beBytes8(6L))
        out.write(beBytes4(100)); out.write(beBytes2(75))
        return out.toByteArray()
    }

    // ============================================================================
    // G3 — Rite of the Re-Guarded Seam — CMPR-absent reclassify tests.
    // Invariant: I-CONTAINER-SHAPE-AT-PARSE.
    // ============================================================================

    /**
     * [P0] Primary reclassify proof.
     *
     * A DSDIFF file where:
     *   - CMPR sub-chunk is ABSENT (compressionType defaults to "DSD " at parser init)
     *   - A valid top-level DST frame chunk is present (with FRTE, so the L679 FRTE guard passes)
     *   - NO top-level DSD data chunk is present
     *
     * Must exit the parser with compressionType == "DST " (reclassified by G3 post-walk guard).
     * Also asserts numFrames/frameRate were populated by FRTE (proving the DST chunk was parsed).
     */
    @Test
    fun `parse -- G3 -- CMPR-absent with DST-frame-chunk reclassifies compressionType to DST`() {
        val dff = buildSyntheticCmprAbsentDstDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 1000L,
            frameRate = 75,
            dstPayloadSize = 64L,
        )
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals(
            "G3 reclassify: CMPR-absent + DST chunk must produce compressionType='DST '",
            "DST ",
            meta.compressionType,
        )
        // FRTE was present and parsed — the DST chunk walk succeeded.
        assertEquals(1000L, meta.numFrames)
        assertEquals(75, meta.frameRate)
        // Duration derives from numFrames/frameRate on the DST path.
        // 1000 * 1000 / 75 = 13 333 ms
        assertEquals(13_333L, meta.durationMs)
    }

    /**
     * Regression — no false reclassify on legitimate uncompressed file.
     *
     * A DSDIFF file with a genuine uncompressed DSD body (sawDsdDataChunk=true) and no DST
     * chunk (sawDstFrameChunk=false) must keep compressionType == "DSD " regardless of whether
     * CMPR was present or absent. Uses the existing buildSyntheticDff builder (CMPR="DSD " present).
     */
    @Test
    fun `parse -- G3 regression -- genuine DSD body keeps compressionType DSD`() {
        val dff = buildSyntheticDff(channelCount = 2, sampleRateHz = 2_822_400L, dsdDataSize = 8192L)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals(
            "G3 regression: uncompressed DSD body must NOT be reclassified",
            "DSD ",
            meta.compressionType,
        )
        assertNull("numFrames must be null on uncompressed path", meta.numFrames)
        assertNull("frameRate must be null on uncompressed path", meta.frameRate)
    }

    /**
     * Regression — legitimate explicit CMPR="DST " still works.
     *
     * A well-formed DST DFF with CMPR="DST " explicitly declared, a proper DST chunk with
     * FRTE, and no DSD data chunk must still produce compressionType == "DST ". The G3
     * reclassify condition (compressionType == "DSD ") is false here, so it is a no-op.
     */
    @Test
    fun `parse -- G3 regression -- explicit CMPR=DST still resolves to DST`() {
        val dff = buildSyntheticDstDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 500L,
            frameRate = 75,
            dstPayloadSize = 64L,
        )
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals(
            "G3 regression: explicit CMPR='DST ' must produce compressionType='DST '",
            "DST ",
            meta.compressionType,
        )
        assertEquals(500L, meta.numFrames)
        assertEquals(75, meta.frameRate)
    }

    /**
     * Regression — dual-chunk rejection still fires when BOTH DSD and DST chunks are present.
     *
     * When sawDsdDataChunk=true AND sawDstFrameChunk=true, the G3 reclassify condition
     * (!sawDsdDataChunk) is false, so reclassify does NOT execute. The dual-chunk guard at
     * L658 must still throw. This pins the non-masking property of the G3 insertion.
     */
    @Test
    fun `parse -- G3 regression -- dual-chunk still rejected when both DSD and DST present`() {
        // Re-use the existing dual-chunk builder with CMPR="DSD " (simulating CMPR-absent-like
        // mislabel) to confirm the reclassify's !sawDsdDataChunk guard keeps it out of the way.
        val dff = buildSyntheticDualChunkDff(cmprValue = "DSD ", dstFirst = false)
        assertDualChunkRejected(dff)

        // Also test with DST-first ordering to confirm order invariance.
        val dffReversed = buildSyntheticDualChunkDff(cmprValue = "DSD ", dstFirst = true)
        assertDualChunkRejected(dffReversed)
    }

    /**
     * Decodability trace — reclassified "DST " routes to DstDecodingDsdByteSource.
     *
     * chooseDsdByteSource branches on compressionType.trimEnd():
     *   "DSD"  → openDsdByteSource (raw DSD base class)
     *   "DST"  → DstDecodingDsdByteSource (native DST decoder)
     *   "WVDSD"→ WavpackDecodingDsdByteSource
     *   else   → error(...)
     *
     * After G3 reclassify, compressionType is "DST ", so trimEnd() == "DST" →
     * DstDecodingDsdByteSource. This test pins that the parser output compressionType
     * is "DST " (trimEnd()=="DST") which is exactly the arm that dispatches to the native
     * DST decoder — not the raw DSD arm. The native bridge itself is not unit-invocable
     * (JNI), but the dispatch key is pure Kotlin and fully verifiable here.
     */
    @Test
    fun `parse -- G3 decodability -- reclassified DST compressionType trims to DST for chooseDsdByteSource dispatch`() {
        val dff = buildSyntheticCmprAbsentDstDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 200L,
            frameRate = 75,
            dstPayloadSize = 32L,
        )
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        // Verify the trim key that chooseDsdByteSource actually uses.
        assertEquals(
            "G3 decodability: reclassified compressionType.trimEnd() must equal 'DST' " +
                "to dispatch to DstDecodingDsdByteSource, not the raw DSD arm",
            "DST",
            meta.compressionType.trimEnd(),
        )
        // Verify it is NOT "DSD" (which would incorrectly route to raw passthrough).
        assertTrue(
            "G3 decodability: compressionType must not trim to 'DSD' after reclassify",
            meta.compressionType.trimEnd() != "DSD",
        )
    }

    // ---- G3 synthetic builder ----

    /**
     * Build a synthetic DSDIFF where the CMPR sub-chunk inside PROP is deliberately ABSENT.
     * The file carries a valid top-level DST frame chunk (with FRTE so FRTE guards pass)
     * and NO top-level DSD data chunk.
     *
     * This is the G3 target shape: CMPR absent → compressionType defaults to "DSD " at
     * parser init → G3 reclassify corrects it to "DST " in the post-walk consistency pass.
     *
     * Delegates to [DstDffSyntheticBuilder.build] with [omitCmpr]=true to produce the
     * CMPR-absent variant.
     */
    private fun buildSyntheticCmprAbsentDstDff(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        numFrames: Long = 1000L,
        frameRate: Int = 75,
        dstPayloadSize: Long = 64L,
    ): ByteArray = DstDffSyntheticBuilder.build(
        channelCount = channelCount,
        sampleRateHz = sampleRateHz,
        numFrames = numFrames,
        frameRate = frameRate,
        dstPayloadSize = dstPayloadSize,
        omitCmpr = true,
    )

    // ---- Fixture-driven tests (gracefully skip when fixtures absent) ----

    @Test
    fun `parse -- fixture 01 EXP_dff -- 8623 frames at 75 fps, 114_97 s duration`() {
        val meta = parseFixtureOrSkip("/dsd/dst/01 - EXP.dff")
        assertEquals("DST ", meta.compressionType)
        assertEquals(8623L, meta.numFrames)
        assertEquals(75, meta.frameRate)
        // 8623 * 1000 / 75 = 114_973 ms (114.973 s); spec lists 114.97 s.
        assertTrue("durationMs $${meta.durationMs} should be ~114_973", abs(meta.durationMs - 114_973L) < 50)
        assertTrue(meta.sampleRateHz > 0)
        assertTrue(meta.channelCount > 0)
    }

    /**
     * Rite of the DSDIFF Counted String + Truncated Form — execution post-audit.
     * Real-fixture regression: EXP.dff carries DIIN(MARK + DIAR + DITI) + COMT per
     * sacd_extract convention. Asserts the full metadata surfacing pipeline:
     *  - DITI count-prefix consumption → title="Exp"
     *  - DIAR count-prefix consumption → artist="The Jimi Hendrix Experience"
     *  - COMT 14-byte header walk → 4 comments, first matches sacd_extract album convention
     */
    @Test
    fun `parse -- fixture 01 EXP_dff -- surfaces DIIN title artist and COMT comments`() {
        val meta = parseFixtureOrSkip("/dsd/dst/01 - EXP.dff")
        assertEquals("Exp", meta.title)
        assertEquals("The Jimi Hendrix Experience", meta.artist)
        assertNotNull("COMT comments must be parsed", meta.comments)
        assertEquals(4, meta.comments!!.size)
        assertEquals("Material ripped from SACD: Axis: Bold As Love", meta.comments!![0].text)
        assertEquals(3, meta.comments!![0].cmtType) // file history
        assertEquals(2018, meta.comments!![0].timeStampYear)
    }

    @Test
    fun `parse -- fixture 01 Folsom Prison Blues_dff -- 12138 frames at 75 fps, 161_84 s duration`() {
        val meta = parseFixtureOrSkip("/dsd/dst/01 - Folsom Prison Blues.dff")
        assertEquals("DST ", meta.compressionType)
        assertEquals(12138L, meta.numFrames)
        assertEquals(75, meta.frameRate)
        // 12138 * 1000 / 75 = 161_840 ms (161.840 s); spec lists 161.84 s.
        assertTrue("durationMs ${meta.durationMs} should be ~161_840", abs(meta.durationMs - 161_840L) < 50)
    }

    // Crusade of the DST-Compressed Source G4 — the prior "metadataOnly=false still
    // throws (I2)" fixture test has been retired in lockstep with the parameter's
    // retirement. DST DFFs now flow through the parser unconditionally. The
    // `chooseDsdByteSource` exhaustive `when` enforces routing safety at the
    // byte-source layer (G4 I3 + I17), not at the parser layer.

    /** Crusade G4-T8 — source-grep regression contract: `metadataOnly` is structurally
     *  retired. The grep test reads the parser source file via [getResourceAsStream]
     *  and asserts the literal string `metadataOnly` is absent, pinning the retirement
     *  against future regressions. (Doc §G4 Test surface, T8.) */
    @Test
    fun `crusade G4-T8 -- metadataOnly parameter retired from DffContainerParser source`() {
        // Read the parser .kt source directly — co-located in the same package, so
        // `javaClass.getResourceAsStream` from this test class can locate it at
        // build time via the test classpath. We fall back to a filesystem read so
        // the test is robust against build-resource layout variations.
        val resourcePath = "/com/voxmachinaaudio/player/audio/dsd/DffContainerParser.kt"
        val src = javaClass.getResourceAsStream(resourcePath)?.bufferedReader()?.use { it.readText() }
            ?: java.io.File("src/main/java/com/voxmachinaaudio/player/audio/dsd/DffContainerParser.kt")
                .takeIf { it.exists() }
                ?.readText()
            ?: java.io.File("app/src/main/java/com/voxmachinaaudio/player/audio/dsd/DffContainerParser.kt")
                .takeIf { it.exists() }
                ?.readText()
        if (src == null) {
            // G4 post-audit P2 (Juris) closure: previously this used `assumeTrue`,
            // which silently skipped on environments where the parser source could
            // not be located — masking real regressions in CI variants. A missing
            // source is a test-environment failure, not a parser-regression
            // outcome; surface as a hard failure so it gets fixed at the test
            // config level rather than swallowed.
            fail(
                "G4-T8 cannot locate DffContainerParser.kt source on test classpath " +
                    "or filesystem (tried classpath '$resourcePath', " +
                    "'src/main/...', 'app/src/main/...'). This is a test-" +
                    "environment failure, not a parser regression — fix the test " +
                    "config so the parser source is reachable."
            )
        }
        // The legal occurrence "metadataOnly" as a TOKEN (parameter name, variable,
        // method ref) must be absent. KDoc fragments referring to the historical
        // retirement are permitted because they document doctrine, not code surface
        // — we filter them out by line-prefix.
        val offendingLines = src!!.lines()
            .withIndex()
            .filter { (_, line) -> line.contains("metadataOnly") }
            .filterNot { (_, line) ->
                // KDoc lines (start with optional whitespace + `*` or `//`) are
                // doctrine references, not code symbols.
                val trimmed = line.trimStart()
                trimmed.startsWith("*") || trimmed.startsWith("//")
            }
        assertTrue(
            "Crusade G4-T8 violation: `metadataOnly` token present at:\n" +
                offendingLines.joinToString("\n") { "  L${it.index + 1}: ${it.value}" },
            offendingLines.isEmpty(),
        )
    }

    // ---- Helpers ----

    private fun parseFixtureOrSkip(resource: String): DffContainerParser.DffMetadata {
        val stream: InputStream? = javaClass.getResourceAsStream(resource)
        assumeTrue("Fixture not present in test resources (gitignored binary): $resource", stream != null)
        return stream!!.use {
            val bytes = it.readBytes()
            DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())
        }
    }

    private fun assertThrowsWithMessage(dff: ByteArray, fragment: String) {
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException containing '$fragment' but parse succeeded")
        } catch (e: DffParseException) {
            assertTrue(
                "Expected message to contain '$fragment' but was: '${e.message}'",
                (e.message ?: "").contains(fragment),
            )
        }
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        outer@ for (i in fromIndex..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    // ---- Synthetic DST builder ----

    /**
     * Build a synthetic DST-compressed DFF for unit testing.
     *
     * Delegates to [DstDffSyntheticBuilder] (G1 closure round 2, L-P2 — extracted to
     * remove duplication with MediaAnnalistFidelityProbeTest).
     */
    private fun buildSyntheticDstDff(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        numFrames: Long = 8623L,
        frameRate: Int = 75,
        dstPayloadSize: Long = 256L,
        frteSizeOverride: Long? = null,
        putBogusBeforeFrte: Boolean = false,
        bogusChunkId: String = "DSTC",
        dstBodyTruncatedToBytes: Long? = null,
        dstBeforeProp: Boolean = false,
    ): ByteArray = DstDffSyntheticBuilder.build(
        channelCount = channelCount,
        sampleRateHz = sampleRateHz,
        numFrames = numFrames,
        frameRate = frameRate,
        dstPayloadSize = dstPayloadSize,
        frteSizeOverride = frteSizeOverride,
        putBogusBeforeFrte = putBogusBeforeFrte,
        bogusChunkId = bogusChunkId,
        dstBodyTruncatedToBytes = dstBodyTruncatedToBytes,
        dstBeforeProp = dstBeforeProp,
    )

    /** Build a DFF with PROP-only contents and no data chunk — used for branched error tests. */
    private fun buildSyntheticPropOnlyDff(compressionType: String): ByteArray {
        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray()); propContent.write(beBytes8(4L)); propContent.write(beBytes4(2_822_400))
        val chnlPayload = ByteBuffer.allocate(2 + 2 * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(2)
        repeat(2) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray()); propContent.write(beBytes8(chnlBytes.size.toLong())); propContent.write(chnlBytes)
        val cmprPayload = compressionType.toByteArray() + byteArrayOf(8) + "compress".toByteArray()
        propContent.write("CMPR".toByteArray()); propContent.write(beBytes8(cmprPayload.size.toLong())); propContent.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) propContent.write(0)
        val propBytes = propContent.toByteArray()

        val totalFormData = (12L + propBytes.size) + 4L
        val out = ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        return out.toByteArray()
    }

    private fun beBytes2(value: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(value.toShort()).array()
}
