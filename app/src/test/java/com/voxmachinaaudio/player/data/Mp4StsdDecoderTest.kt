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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tests for [Mp4StsdDecoder].
 *
 * Campaign of the Honored Witnesses — G8.
 */
class Mp4StsdDecoderTest {

    private fun be4(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun atom(type: String, body: ByteArray): ByteArray {
        require(type.length == 4)
        val out = ByteArrayOutputStream()
        out.write(be4(8 + body.size))
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(body)
        return out.toByteArray()
    }

    /**
     * Build a minimal AudioSampleEntry body for a given codec 4CC.
     * Layout per ISO/IEC 14496-12 §8.5.2 (28 bytes after the 8B atom header):
     *  6B reserved / u16 dref / 8B reserved / u16 channels / u16 sampleSize / 4B reserved / u32 sampleRate
     */
    private fun audioSampleEntry(
        codec: String,
        channels: Int = 2,
        sampleSize: Int = 16,
        sampleRateInt: Int = 44100,
        cookieChildren: ByteArray = ByteArray(0),
    ): ByteArray {
        val ase = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN)
        ase.put(ByteArray(6))                 // reserved
        ase.putShort(1)                       // dref
        ase.put(ByteArray(8))                 // reserved (version+revision+vendor)
        ase.putShort(channels.toShort())
        ase.putShort(sampleSize.toShort())
        ase.put(ByteArray(4))                 // pre-defined+reserved
        ase.putShort(sampleRateInt.toShort()) // top 16 of 16.16
        ase.putShort(0)
        val body = ase.array() + cookieChildren
        return atom(codec, body)
    }

    /** Wrap one or more sample-entry atoms inside an `stsd` body. */
    private fun stsd(entries: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0))    // full-box version+flags
        out.write(be4(1))                     // entry-count
        out.write(entries)
        return out.toByteArray()
    }

    private fun mdhdV0(timeScale: Int, duration: Int): ByteArray {
        val out = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        out.put(byteArrayOf(0, 0, 0, 0))      // version=0 + flags
        out.putInt(0)                         // creation
        out.putInt(0)                         // modification
        out.putInt(timeScale)
        out.putInt(duration)
        out.putShort(0)                       // language
        out.putShort(0)                       // pre-defined
        return out.array()
    }

    @Test
    fun mp4a_aac_bitdepth_is_null_per_i16() {
        val stsdBody = stsd(audioSampleEntry("mp4a"))
        val mdhd = mdhdV0(44100, 44100 * 3)
        val f = Mp4StsdDecoder.decode(stsdBody, mdhd)
        assertNotNull(f)
        assertEquals("mp4a", f!!.codec4cc)
        assertEquals(44100, f.sampleRate)
        assertNull("AAC bitDepth must be null per I16", f.bitDepth)
        assertEquals(3000L, f.durationMs)
    }

    @Test
    fun alac_bitdepth_from_cookie() {
        // `alac` child atom: 4B v+flags, then 24B ALACSpecificConfig — byte 5 = bitDepth.
        val alacCfg = ByteArray(24).also { it[5] = 24 }
        val alacChild = atom("alac", byteArrayOf(0, 0, 0, 0) + alacCfg)
        val stsdBody = stsd(audioSampleEntry("alac", sampleSize = 16, cookieChildren = alacChild))
        val f = Mp4StsdDecoder.decode(stsdBody, mdhdV0(44100, 44100))
        assertNotNull(f)
        assertEquals("alac", f!!.codec4cc)
        assertEquals(24, f.bitDepth)
    }

    @Test
    fun flac_bitdepth_from_streaminfo() {
        // dfLa: 4B v+flags, 4B block header, 34B STREAMINFO.
        // STREAMINFO bytes 12..13 encode (depth-1) in bits as: byte12 bit0 = high, byte13 bits 7..4 = low (4 bits).
        // For 24-bit FLAC: raw = 23 = 0b10111 → byte12 bit0 = 1, byte13 high nibble = 0111.
        val streaminfo = ByteArray(34)
        streaminfo[12] = 0x01                                // bit 0 set → high bit of (depth-1)
        streaminfo[13] = (0x07 shl 4).toByte()               // low 4 bits = 0111 → depth-1 = 23 → depth = 24
        val dfLaBody = byteArrayOf(0, 0, 0, 0) + byteArrayOf(0, 0, 0, 0) + streaminfo
        val dfLaChild = atom("dfLa", dfLaBody)
        val stsdBody = stsd(audioSampleEntry("fLaC", sampleSize = 16, sampleRateInt = 48000, cookieChildren = dfLaChild))
        val f = Mp4StsdDecoder.decode(stsdBody, mdhdV0(48000, 48000 * 2))
        assertNotNull(f)
        assertEquals("fLaC", f!!.codec4cc)
        assertEquals(24, f.bitDepth)
        assertEquals(48000, f.sampleRate)
        assertEquals(2000L, f.durationMs)
    }

    @Test
    fun unknown_codec_surfaces_codec_string() {
        val stsdBody = stsd(audioSampleEntry("mhm1"))
        val f = Mp4StsdDecoder.decode(stsdBody, mdhdV0(48000, 48000))
        assertNotNull(f)
        assertEquals("mhm1", f!!.codec4cc)
    }

    @Test
    fun truncated_stsd_rejects() {
        assertNull(Mp4StsdDecoder.decode(ByteArray(4), null))
        assertNull(Mp4StsdDecoder.decode(null, null))
    }

    @Test
    fun zero_duration_when_mdhd_absent() {
        val stsdBody = stsd(audioSampleEntry("mp4a"))
        val f = Mp4StsdDecoder.decode(stsdBody, null)
        assertNotNull(f)
        assertEquals(0L, f!!.durationMs)
    }
}
