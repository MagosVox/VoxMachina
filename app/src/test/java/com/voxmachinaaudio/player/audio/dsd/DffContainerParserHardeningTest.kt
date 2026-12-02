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
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Triune Witness Gate 1 — symmetric DFF parser hardening (DFF-1, DFF-2, DFF-3).
 *
 * - DFF-1: top-level `chunkSize < 0` rejected (negative chunkSize would corrupt
 *   the position tracker via skipExact's loop-exit-on-negative behavior).
 * - DFF-2: `dataSize > Long.MAX_VALUE / 8` rejected (multiplication-overflow guard
 *   on `dataSize * 8 / channelCount` at line 1048).
 * - DFF-3: `formDataSize <= 0 || formDataSize > Long.MAX_VALUE - 12` rejected
 *   (FRM8 envelope must be strictly positive; large values overflow `12L + formDataSize`).
 *
 * Plus a regression test confirming valid DFF corpus continues to parse cleanly.
 */
class DffContainerParserHardeningTest {

    private fun beLong(n: Long): ByteArray = ByteBuffer.allocate(8)
        .order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    /** Build a minimal valid DFF: FRM8 + DSD form + PROP(FS, CHNL, CMPR) + DSD data. */
    private fun buildValidDff(
        sampleRateHz: Int = 2_822_400,
        channelCount: Int = 2,
        dataPayload: ByteArray = ByteArray(64),
    ): ByteArray {
        // Build PROP body: propType "SND " + FS chunk + CHNL chunk + CMPR chunk.
        val propType = "SND ".toByteArray(Charsets.US_ASCII)
        val fsChunk = "FS  ".toByteArray(Charsets.US_ASCII) + beLong(4L) +
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(sampleRateHz).array()
        val chnlChunk = "CHNL".toByteArray(Charsets.US_ASCII) + beLong(2L) +
            ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(channelCount.toShort()).array()
        val cmprChunkBody = "DSD ".toByteArray(Charsets.US_ASCII)
        val cmprChunk = "CMPR".toByteArray(Charsets.US_ASCII) + beLong(cmprChunkBody.size.toLong()) +
            cmprChunkBody
        val propBody = propType + fsChunk + chnlChunk + cmprChunk
        val propChunk = "PROP".toByteArray(Charsets.US_ASCII) + beLong(propBody.size.toLong()) +
            propBody
        val dsdDataChunk = "DSD ".toByteArray(Charsets.US_ASCII) + beLong(dataPayload.size.toLong()) +
            dataPayload
        val formBody = "DSD ".toByteArray(Charsets.US_ASCII) + propChunk + dsdDataChunk
        // FRM8 envelope: magic + formDataSize + form-body-bytes.
        // formDataSize = bytes after the 12-byte FRM8 header.
        return "FRM8".toByteArray(Charsets.US_ASCII) + beLong(formBody.size.toLong()) + formBody
    }

    /** Build a DFF whose FRM8 formDataSize is overridden (for DFF-3 counterexamples). */
    private fun buildDffWithFormDataSize(formDataSize: Long): ByteArray {
        val tail = "DSD ".toByteArray(Charsets.US_ASCII) + ByteArray(64) // bogus form body
        return "FRM8".toByteArray(Charsets.US_ASCII) + beLong(formDataSize) + tail
    }

    // ---- DFF-3 ----

    @Test
    fun `DFF-3 -- formDataSize zero rejected`() {
        try {
            val bytes = buildDffWithFormDataSize(0L)
            DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())
            throw AssertionError("Expected DffParseException for formDataSize=0")
        } catch (e: DffParseException) {
            assert(e.message!!.contains("formDataSize")) {
                "DFF-3 message must name formDataSize; got: ${e.message}"
            }
        }
    }

    @Test(expected = DffParseException::class)
    fun `DFF-3 -- formDataSize negative rejected`() {
        val bytes = buildDffWithFormDataSize(-1L)
        DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    @Test(expected = DffParseException::class)
    fun `DFF-3 -- formDataSize at Long MAX_VALUE rejected (would overflow 12L + formDataSize)`() {
        val bytes = buildDffWithFormDataSize(Long.MAX_VALUE)
        DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    @Test(expected = DffParseException::class)
    fun `DFF-3 -- formDataSize equal to Long MAX_VALUE minus 11 rejected`() {
        // 12 + (MAX-11) = MAX+1 → overflows. Boundary case.
        val bytes = buildDffWithFormDataSize(Long.MAX_VALUE - 11L)
        DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    // ---- DFF-1: negative top-level chunkSize ----

    @Test
    fun `DFF-1 -- negative top-level chunkSize rejected`() {
        // Build a DFF where the FIRST top-level chunk (PROP) has chunkSize = -1.
        // FRM8 + valid formDataSize + form-type "DSD " + chunk header with negative size.
        val propChunkHeader = "PROP".toByteArray(Charsets.US_ASCII) + beLong(-1L)
        val tailPadding = ByteArray(64) // bogus body
        val formBody = "DSD ".toByteArray(Charsets.US_ASCII) + propChunkHeader + tailPadding
        val dff = "FRM8".toByteArray(Charsets.US_ASCII) + beLong(formBody.size.toLong()) + formBody
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            throw AssertionError("Expected DffParseException for negative chunkSize")
        } catch (e: DffParseException) {
            assert(e.message!!.contains("chunkSize") || e.message!!.contains("negative")) {
                "DFF-1 message must name negative chunkSize; got: ${e.message}"
            }
        }
    }

    // ---- DFF-2: multiplication-overflow guard on data chunk dataSize ----

    @Test
    fun `DFF-2 -- DSD data chunk dataSize at MAX_VALUE divided by 8 plus 1 rejected (overflow guard)`() {
        // Mirror DSF Rule 5: defense-in-depth guard at `DffContainerParser.kt:1043`.
        // The DSD data chunk's `chunkSize` is the dataSize. Build a DFF whose DSD data
        // chunk declares an oversized chunkSize that would overflow `dataSize * 8L`.
        //
        // Strategy: build a valid PROP envelope (FS + CHNL + CMPR), then a malformed DSD
        // data chunk header with chunkSize = Long.MAX_VALUE / 8 + 1. The parser reads
        // only the 12-byte chunk header before invoking the overflow guard — so the
        // tail need not contain the declared payload.
        val propType = "SND ".toByteArray(Charsets.US_ASCII)
        val fsChunk = "FS  ".toByteArray(Charsets.US_ASCII) + beLong(4L) +
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(2_822_400).array()
        val chnlChunk = "CHNL".toByteArray(Charsets.US_ASCII) + beLong(2L) +
            ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(2.toShort()).array()
        val cmprBody = "DSD ".toByteArray(Charsets.US_ASCII)
        val cmprChunk = "CMPR".toByteArray(Charsets.US_ASCII) + beLong(cmprBody.size.toLong()) + cmprBody
        val propBody = propType + fsChunk + chnlChunk + cmprChunk
        val propChunk = "PROP".toByteArray(Charsets.US_ASCII) + beLong(propBody.size.toLong()) + propBody

        // Oversized DSD data chunk — chunkSize = MAX/8 + 1.
        val oversizedDataSize = (Long.MAX_VALUE / 8L) + 1L
        val dsdDataChunk = "DSD ".toByteArray(Charsets.US_ASCII) + beLong(oversizedDataSize)
        // Note: do NOT include payload bytes — the parser throws at the overflow guard
        // before attempting to skip the declared `dataSize` bytes.

        val formBody = "DSD ".toByteArray(Charsets.US_ASCII) + propChunk + dsdDataChunk
        val dff = "FRM8".toByteArray(Charsets.US_ASCII) + beLong(formBody.size.toLong()) + formBody

        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            throw AssertionError("Expected DffParseException for dataSize > Long.MAX_VALUE / 8")
        } catch (e: DffParseException) {
            val msg = e.message ?: ""
            assert(msg.contains("Long.MAX_VALUE") || msg.contains("multiplication-overflow") || msg.contains("overflow")) {
                "DFF-2 message must name the overflow guard; got: $msg"
            }
        }
    }

    // ---- I17 regression: valid DFF corpus parses cleanly post-hardening ----

    @Test
    fun `I17 -- valid DFF corpus parses without false rejection`() {
        val dff = buildValidDff()
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals(2_822_400L, meta.sampleRateHz)
        assertEquals(2, meta.channelCount)
        assertEquals("DSD ", meta.compressionType)
    }
}
