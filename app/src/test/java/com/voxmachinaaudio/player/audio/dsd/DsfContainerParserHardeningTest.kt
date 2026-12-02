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
 * Triune Witness Gate 1 — DSF parser bounds-check pass (5 rules + DSF/DFF symmetry).
 *
 * Each rule is exercised by a parametric counterexample. The valid-corpus regression
 * (I15) is exercised by [validCorpusRegression] — bps∈{1,8} with sane bounds must
 * parse cleanly post-hardening with zero false-rejection.
 *
 * Counterexample shapes:
 * - Rule 1: `dataChunkSize < DATA_CHUNK_HEADER_SIZE (12)` → negative dataSize would yield
 *   negative duration; hardening rejects.
 * - Rule 2: `dataSize > totalFileSize - dataOffset` (when totalFileSize > 0) → declared
 *   data chunk exceeds available bytes; hardening rejects.
 * - Rule 3: `metadataOffset > 0 && metadataOffset < dataOffset + dataSize` → ID3v2 chunk
 *   would overlap the audio body; spec-violating; hardening rejects.
 * - Rule 4: `metadataOffset > 0 && totalFileSize > 0 && metadataOffset >= totalFileSize`
 *   → ID3v2 chunk past EOF; hardening rejects.
 * - Rule 5: `dataSize > Long.MAX_VALUE / 8` → multiplication-overflow guard.
 *
 * Carve-outs verified:
 * - Rule 2 + Rule 4 BOTH carve out `totalFileSize == 0` (encoder-unknown-size convention) —
 *   a fixture with `totalFileSize=0` and a non-zero `metadataOffset` parses successfully.
 */
class DsfContainerParserHardeningTest {

    private fun buildDsfRaw(
        totalFileSize: Long,
        metadataOffset: Long,
        dataChunkSize: Long,
        bitsPerSample: Int = 1,
        channelCount: Int = 2,
        sampleRateHz: Int = 2_822_400,
        sampleCountPerChannel: Long = 2_822_400L,
        dataPayloadSize: Int = 4096 * 2,
    ): ByteArray {
        val buf = ByteBuffer.allocate(92 + dataPayloadSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L)
        buf.putLong(totalFileSize)
        buf.putLong(metadataOffset)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)
        buf.putInt(1) // format version
        buf.putInt(0) // format id
        buf.putInt(2) // channel type (stereo)
        buf.putInt(channelCount)
        buf.putInt(sampleRateHz)
        buf.putInt(bitsPerSample)
        buf.putLong(sampleCountPerChannel)
        buf.putInt(4096)
        buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putLong(dataChunkSize)
        repeat(dataPayloadSize) { buf.put(0x00.toByte()) }
        return buf.array()
    }

    // ---- Rule 1: dataChunkSize < 12 ----

    @Test
    fun `Rule 1 -- dataChunkSize zero rejected`() {
        val dsf = buildDsfRaw(totalFileSize = 92L, metadataOffset = 0L, dataChunkSize = 0L)
        try {
            DsfContainerParser.parse(ByteArrayInputStream(dsf))
            throw AssertionError("Expected DsfParseException for dataChunkSize=0")
        } catch (e: DsfParseException) {
            assert(e.message!!.contains("data chunk size") ||
                   e.message!!.contains("dataChunkSize") ||
                   e.message!!.contains("12-byte")) {
                "Rule 1 message must name the chunk-header bound; got: ${e.message}"
            }
        }
    }

    @Test(expected = DsfParseException::class)
    fun `Rule 1 -- dataChunkSize 11 rejected`() {
        DsfContainerParser.parse(ByteArrayInputStream(
            buildDsfRaw(totalFileSize = 100L, metadataOffset = 0L, dataChunkSize = 11L)
        ))
    }

    // ---- Rule 2: dataSize exceeds totalFileSize - dataOffset ----

    @Test
    fun `Rule 2 -- oversized dataSize rejected with mandated message format`() {
        // totalFileSize claims 200 bytes but data chunk claims 1MB+12 (dataSize=1MB)
        val dsf = buildDsfRaw(totalFileSize = 200L, metadataOffset = 0L, dataChunkSize = 1_000_000L + 12L)
        try {
            DsfContainerParser.parse(ByteArrayInputStream(dsf))
            throw AssertionError("Expected DsfParseException for oversized dataSize")
        } catch (e: DsfParseException) {
            // Mandated message format per rev8 P2: must include all three values for
            // unambiguous post-mortem reading.
            val msg = e.message ?: ""
            assert(msg.contains("dataSize") && msg.contains("totalFileSize") && msg.contains("dataOffset")) {
                "Rule 2 message must name dataSize, totalFileSize, AND dataOffset; got: $msg"
            }
        }
    }

    // ---- Rule 3: metadataOffset overlapping audio body ----

    @Test(expected = DsfParseException::class)
    fun `Rule 3 -- metadataOffset overlapping audio body rejected`() {
        // dataOffset=92, dataSize=8192 → audio ends at 8284. metadataOffset=100 overlaps.
        DsfContainerParser.parse(ByteArrayInputStream(
            buildDsfRaw(totalFileSize = 100_000L, metadataOffset = 100L, dataChunkSize = 8192L + 12L)
        ))
    }

    // ---- Rule 4: metadataOffset past totalFileSize ----

    @Test(expected = DsfParseException::class)
    fun `Rule 4 -- metadataOffset past totalFileSize rejected`() {
        // totalFileSize=10000, metadataOffset=20000 (past EOF claim)
        DsfContainerParser.parse(ByteArrayInputStream(
            buildDsfRaw(totalFileSize = 10_000L, metadataOffset = 20_000L, dataChunkSize = 8192L + 12L)
        ))
    }

    // ---- Rule 4 carve-out: totalFileSize == 0 with non-zero metadataOffset ----

    @Test
    fun `Rules 2 and 4 carve-out -- totalFileSize zero with non-zero metadataOffset accepted`() {
        // Encoder writes totalFileSize=0 ("unknown size") but a valid metadataOffset.
        // Both Rule 2 and Rule 4 must carve this out; otherwise rev6 P1-A regression.
        // metadataOffset must still be after audio body (Rule 3 still applies).
        val dataPayloadSize = 4096 * 2
        val dataChunkSize = dataPayloadSize.toLong() + 12L
        val audioEnd = 92L + dataPayloadSize.toLong()
        val dsf = buildDsfRaw(
            totalFileSize = 0L,
            metadataOffset = audioEnd, // exactly at audio end — Rule 3 PASSES (>=)
            dataChunkSize = dataChunkSize,
            dataPayloadSize = dataPayloadSize,
        )
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))
        assertEquals(0L, meta.totalFileSize)
        assertEquals(audioEnd, meta.metadataOffset)
    }

    // ---- Rule 5: multiplication-overflow guard on `dataSize * 8L` ----

    @Test
    fun `Rule 5 -- dataSize at Long MAX_VALUE divided by 8 plus 1 rejected (overflow guard)`() {
        // Defense-in-depth guard: Rule 2 alone does NOT prevent multiplication overflow
        // because `Long.MAX_VALUE - 92` >> `Long.MAX_VALUE / 8`. For dataSize in
        // [Long.MAX_VALUE/8 + 1, Long.MAX_VALUE - 92], Rule 2 passes but `dataSize * 8L`
        // overflows. Rule 5 closes this hole independently.
        //
        // Build a fixture where:
        //   - dataChunkSize satisfies Rule 1 (>= 12)
        //   - totalFileSize is set to MAX_VALUE so Rule 2 passes (dataSize ≤ MAX-92)
        //   - metadataOffset = 0 so Rules 3 and 4 trivially pass
        //   - dataChunkSize = (Long.MAX_VALUE / 8) + 1 + 12 → dataSize = MAX/8 + 1
        //   - Rule 5 then fires because dataSize > MAX/8.
        val overflowDataSize = (Long.MAX_VALUE / 8L) + 1L
        val overflowDataChunkSize = overflowDataSize + 12L
        val dsf = buildDsfRaw(
            totalFileSize = Long.MAX_VALUE,
            metadataOffset = 0L,
            dataChunkSize = overflowDataChunkSize,
            dataPayloadSize = 64, // tiny payload — parser only reads the data CHUNK HEADER, not the body
        )
        try {
            DsfContainerParser.parse(ByteArrayInputStream(dsf))
            throw AssertionError("Expected DsfParseException for dataSize > Long.MAX_VALUE / 8")
        } catch (e: DsfParseException) {
            val msg = e.message ?: ""
            assert(msg.contains("Long.MAX_VALUE") || msg.contains("multiplication-overflow") || msg.contains("overflow")) {
                "Rule 5 message must name the overflow guard; got: $msg"
            }
        }
    }

    // ---- I15 — regression: valid corpus parses cleanly post-hardening ----

    @Test
    fun `I15 -- valid bps=1 fixture parses without false rejection`() {
        val dataPayloadSize = 4096 * 2
        val dataChunkSize = dataPayloadSize.toLong() + 12L
        val totalFileSize = 92L + dataChunkSize
        val dsf = buildDsfRaw(
            totalFileSize = totalFileSize,
            metadataOffset = 0L,
            dataChunkSize = dataChunkSize,
            bitsPerSample = 1,
            dataPayloadSize = dataPayloadSize,
        )
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))
        assertEquals(1, meta.bitsPerSample)
        assertEquals(DsdBitOrder.LSB_FIRST, meta.bitOrder)
    }

    @Test
    fun `I15 -- valid bps=8 fixture parses without false rejection`() {
        val dataPayloadSize = 4096 * 2
        val dataChunkSize = dataPayloadSize.toLong() + 12L
        val totalFileSize = 92L + dataChunkSize
        val dsf = buildDsfRaw(
            totalFileSize = totalFileSize,
            metadataOffset = 0L,
            dataChunkSize = dataChunkSize,
            bitsPerSample = 8,
            dataPayloadSize = dataPayloadSize,
        )
        val meta = DsfContainerParser.parse(ByteArrayInputStream(dsf))
        assertEquals(8, meta.bitsPerSample)
        assertEquals(DsdBitOrder.MSB_FIRST, meta.bitOrder)
    }
}
