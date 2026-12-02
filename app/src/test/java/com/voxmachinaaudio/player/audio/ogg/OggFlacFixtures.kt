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

package com.voxmachinaaudio.player.audio.ogg

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ogg-FLAC files built as bytes (Xiph's FLAC-to-Ogg mapping): a mapping-header page and a
 * second page holding one metadata block. Shared by [OggFlacExtractorTest] and
 * `KeptWitnessEndToEndTest` (Rite of the Kept Witness — G2).
 */
internal object OggFlacFixtures {

    fun leU32(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun leI64(n: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()
    fun be24(n: Int): ByteArray = byteArrayOf((n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

    /** One Ogg page (serial 1, granule 0, CRC zero) carrying [packets], laced. */
    fun page(headerType: Int, seqno: Int, packets: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("OggS")); out.write(0); out.write(headerType)
        out.write(leI64(0L)); out.write(leU32(1)); out.write(leU32(seqno))
        out.write(ByteArray(4))
        val lacing = ByteArrayOutputStream()
        for (p in packets) {
            var left = p.size
            while (left >= 255) { lacing.write(255); left -= 255 }
            lacing.write(left)
        }
        val lacingBytes = lacing.toByteArray()
        out.write(lacingBytes.size); out.write(lacingBytes)
        for (p in packets) out.write(p)
        return out.toByteArray()
    }

    /** STREAMINFO body (34 bytes): [rate] Hz, 2 channels, [bits] bits, [totalSamples] samples. */
    fun streamInfoBody(rate: Int, bits: Int, totalSamples: Long): ByteArray {
        val b = ByteArray(34)
        b[0] = 0x10; b[1] = 0x00; b[2] = 0x10; b[3] = 0x00 // min/max block size 4096
        // bytes 10..17: rate(20) | channels-1 (3) | bps-1 (5) | total samples (36)
        val packed = (rate.toLong() shl 44) or (1L shl 41) or ((bits - 1).toLong() shl 36) or totalSamples
        for (i in 0 until 8) b[10 + i] = (packed shr (56 - 8 * i)).toByte()
        return b
    }

    /**
     * Ogg-FLAC mapping header packet (51 bytes): 0x7F "FLAC" 1.0, header count, "fLaC", the
     * STREAMINFO block. [declaredStreamInfoLength] is the length its block header declares;
     * the body written is always 34 bytes.
     */
    fun mappingHeader(
        rate: Int = 96_000,
        bits: Int = 24,
        totalSamples: Long = 96_000L * 3,
        declaredStreamInfoLength: Int = 34,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x7F); out.write(ascii("FLAC")); out.write(1); out.write(0)
        out.write(0); out.write(1) // one further header packet
        out.write(ascii("fLaC"))
        out.write(0x00); out.write(be24(declaredStreamInfoLength)) // STREAMINFO, not last
        out.write(streamInfoBody(rate, bits, totalSamples))
        return out.toByteArray()
    }

    /** A native FLAC VORBIS_COMMENT block (type 4) as the mapping's second packet. */
    fun commentBlock(vararg entries: String): ByteArray {
        val body = ByteArrayOutputStream()
        val vendor = ascii("test")
        body.write(leU32(vendor.size)); body.write(vendor)
        body.write(leU32(entries.size))
        for (e in entries) { val eb = e.toByteArray(Charsets.UTF_8); body.write(leU32(eb.size)); body.write(eb) }
        val bodyBytes = body.toByteArray()
        return byteArrayOf(0x04) + be24(bodyBytes.size) + bodyBytes
    }

    val fullTags = arrayOf(
        "TITLE=Sibling", "ARTIST=Voice", "ALBUM=Choir",
        "ALBUMARTIST=Choir Master", "GENRE=Chant", "COMPOSER=Cantor", "ISRC=USXXX0000001",
    )

    /** A whole Ogg-FLAC file: the mapping header page, then [second] as packet 1. */
    fun oggFlac(
        second: ByteArray = commentBlock(*fullTags),
        header: ByteArray = mappingHeader(),
    ): ByteArray = page(0x02, 0, listOf(header)) + page(0x00, 1, listOf(second))
}
