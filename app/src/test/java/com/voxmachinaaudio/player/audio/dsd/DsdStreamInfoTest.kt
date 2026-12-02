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
 * Triune Witness Gate 1 — `DsfMetadata.toStreamInfo()` bit-order propagation invariant.
 *
 * Pre-rite: `toStreamInfo()` hardcoded `bitOrder = DsdBitOrder.LSB_FIRST` regardless of
 * the parsed `bitsPerSample` field. Post-G1: the bit-order field is propagated from the
 * parsed `DsfMetadata.bitOrder` — bps=1 emits LSB_FIRST, bps=8 emits MSB_FIRST.
 *
 * This is the conversion seam that G2 makes live by replacing inline `DsdStreamInfo`
 * constructions in `tryParseDsdHeader` with `m.toStreamInfo()` calls.
 */
class DsdStreamInfoTest {

    private fun buildSyntheticDsfBytes(bitsPerSample: Int): ByteArray {
        val dataPayloadSize = 4096 * 2
        val dataChunkSize = dataPayloadSize.toLong() + 12L
        val totalFileSize = 92L + dataChunkSize
        val buf = ByteBuffer.allocate(92 + dataPayloadSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L); buf.putLong(totalFileSize); buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)
        buf.putInt(1); buf.putInt(0); buf.putInt(2); buf.putInt(2)
        buf.putInt(2_822_400)
        buf.putInt(bitsPerSample)
        buf.putLong(2_822_400L)
        buf.putInt(4096); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII)); buf.putLong(dataChunkSize)
        repeat(dataPayloadSize) { buf.put(0x00.toByte()) }
        return buf.array()
    }

    @Test
    fun `toStreamInfo -- bps=1 DSF emits LSB_FIRST`() {
        val meta = DsfContainerParser.parse(ByteArrayInputStream(buildSyntheticDsfBytes(1)))
        val info = meta.toStreamInfo()
        assertEquals(DsdBitOrder.LSB_FIRST, info.bitOrder)
    }

    @Test
    fun `toStreamInfo -- bps=8 DSF emits MSB_FIRST (Triune Witness G1 P0 fix)`() {
        // The load-bearing assertion: without G1's bit-order propagation, this would
        // emit LSB_FIRST and downstream playback would invert bits → white noise.
        val meta = DsfContainerParser.parse(ByteArrayInputStream(buildSyntheticDsfBytes(8)))
        val info = meta.toStreamInfo()
        assertEquals(DsdBitOrder.MSB_FIRST, info.bitOrder)
    }

    @Test
    fun `toStreamInfo -- propagates audio props from DsfMetadata`() {
        val meta = DsfContainerParser.parse(ByteArrayInputStream(buildSyntheticDsfBytes(1)))
        val info = meta.toStreamInfo()
        assertEquals(meta.sampleRateHz, info.sampleRateHz)
        assertEquals(meta.channelCount, info.channelCount)
        assertEquals(meta.sampleCountPerChannel, info.sampleCountPerChannel)
        assertEquals(meta.dsdRate, info.dsdRate)
        assertEquals(meta.durationMs, info.durationMs)
        assertEquals(meta.blockSizePerChannel, info.blockSizePerChannel)
        assertEquals(meta.dataOffset, info.dataOffset)
        assertEquals(meta.dataSize, info.dataSize)
        // BLOCK_PER_CHANNEL is the DSF default per DsdStreamInfo.kt:59.
        assertEquals(DsdInterleaveMode.BLOCK_PER_CHANNEL, info.interleaveMode)
    }
}
