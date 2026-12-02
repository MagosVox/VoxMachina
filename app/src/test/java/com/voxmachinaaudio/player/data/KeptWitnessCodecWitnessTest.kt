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

import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.audio.mp4.Mp4Extractor
import com.voxmachinaaudio.player.audio.wav.WavExtractor
import com.voxmachinaaudio.player.common.CodecClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The witness half of the Rite of the Kept Witness — G1: each reader's codec, in FFmpeg's names,
 * set only where the reader knows it.
 *  - Closure: every name the WAV and AIFF / AIFF-C readers can record is one the Gilded Warden's
 *    codec table classifies (never UNKNOWN): the compressed names LOSSY, the PCM names
 *    UNCOMPRESSED, so a recorded codec never turns a WAV/AIFF row UNKNOWN.
 *  - WAV / AIFF: PCM is named by container width, integer or float, and byte order (a PCM read
 *    then overwrites a stale lossy codec through the cascade); μ-law, A-law, ADPCM and the
 *    listed compressed 4CCs record theirs; an unlisted compressed tag, or a PCM width with no
 *    name, records none.
 *  - MP4: `alac` / `mp4a` / `fLaC` name `alac` / `aac` / `flac`; anything else, none.
 *  - FFmpeg probe: a name the codec table does not know (the wrapper's `"unknown"`, a blank, or
 *    a decoder the table lacks) maps to null; the field defaults null.
 *
 * TA1: each mapping and its classification. TA2: a mapped name outside the codec table would turn
 * every such row UNKNOWN (step 4 of the combination rule); a PCM name that classified otherwise
 * would move a plain WAV off its base verdict. TA3: exact names and classes.
 */
class KeptWitnessCodecWitnessTest {

    // ── Closure over classifyCodec ──────────────────────────────────────────────

    @Test
    fun `every WAV and AIFF-C codec name the readers can record is inside classifyCodec`() {
        val names = WavExtractor.NON_PCM_CODEC_NAMES.values + AiffMetadataDecoder.AIFC_CODEC_NAMES.values
        assertTrue(names.isNotEmpty())
        for (name in names) {
            val cls = LosslessContainerOracle.classifyCodec(name)
            assertTrue("$name must be classified, was $cls", cls != CodecClass.UNKNOWN)
            assertEquals("$name is a lossy codec", CodecClass.LOSSY, cls)
        }
    }

    @Test
    fun `every PCM name the WAV and AIFF readers can emit is UNCOMPRESSED in classifyCodec`() {
        val wav = mutableSetOf<String>()
        for (bits in 1..64) {
            WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0001, bits)))?.let { wav += it }
            WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0003, bits)))?.let { wav += it }
            WavExtractor.codecName(WavExtractor.parseFmt(extensible(bits, subFormat = 0x0001)))?.let { wav += it }
            WavExtractor.codecName(WavExtractor.parseFmt(extensible(bits, subFormat = 0x0003)))?.let { wav += it }
        }
        val aiff = mutableSetOf<String>()
        for (bits in 1..64) {
            AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFF", comm(null, bits)))?.let { aiff += it }
            for (cc in listOf("NONE", "twos", "sowt", "fl32", "fl64", "raw ")) {
                AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFC", comm(cc, bits)))?.let { aiff += it }
            }
        }
        assertEquals(setOf("pcm_u8", "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_s64le", "pcm_f32le", "pcm_f64le"), wav)
        assertEquals(
            setOf("pcm_s8", "pcm_s16be", "pcm_s24be", "pcm_s32be", "pcm_s64be", "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32be", "pcm_f64be", "pcm_u8"),
            aiff,
        )
        for (name in wav + aiff) {
            assertEquals(name, CodecClass.UNCOMPRESSED, LosslessContainerOracle.classifyCodec(name))
        }
    }

    // ── WAV ─────────────────────────────────────────────────────────────────────

    private fun fmt(tag: Int, bits: Int = 16): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(tag.toShort()).putShort(2).putInt(44_100).putInt(176_400).putShort(4).putShort(bits.toShort())
        .array()

    /** WAVE_FORMAT_EXTENSIBLE `fmt ` body: container [bits], valid bits 24, the given sub-format tag. */
    private fun extensible(bits: Int, subFormat: Int): ByteArray = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(0xFFFE.toShort()).putShort(2).putInt(44_100).putInt(352_800).putShort(8).putShort(bits.toShort())
        .putShort(22).putShort(24).putInt(3).putShort(subFormat.toShort()).put(ByteArray(14))
        .array()

    @Test
    fun `a PCM-family WAV names PCM by container width, integer or float, little-endian`() {
        assertEquals("pcm_s16le", WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0001, 16))))
        assertEquals("pcm_s24le", WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0001, 24))))
        assertEquals("pcm_u8", WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0001, 8))))
        assertEquals("pcm_f32le", WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0003, 32))))
        assertEquals("pcm_f64le", WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0003, 64))))
        assertEquals("24 valid bits in a 32-bit container: the container names it", "pcm_s32le", WavExtractor.codecName(WavExtractor.parseFmt(extensible(32, 0x0001))))
        assertEquals("pcm_f32le", WavExtractor.codecName(WavExtractor.parseFmt(extensible(32, 0x0003))))
        assertNull("a float width with no name", WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0003, 16))))
        assertNull("an EXTENSIBLE sub-format that is neither", WavExtractor.codecName(WavExtractor.parseFmt(extensible(16, 0x0055))))
        assertEquals(
            LosslessContainerOracle.classifyMime("audio/wav", false),
            LosslessContainerOracle.classify("audio/wav", WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0001))), false),
        )
        assertNull("no fmt chunk, no codec", WavExtractor.codecName(null))
    }

    @Test
    fun `mu-law, A-law and ADPCM WAVs record their codec and classify Lossy`() {
        val expected = mapOf(0x0007 to "pcm_mulaw", 0x0006 to "pcm_alaw", 0x0002 to "adpcm_ms", 0x0011 to "adpcm_ima_wav")
        for ((tag, name) in expected) {
            val codec = WavExtractor.codecName(WavExtractor.parseFmt(fmt(tag, bits = 8)))
            assertEquals(name, codec)
            assertEquals(CodecClass.LOSSY, LosslessContainerOracle.classify("audio/wav", codec, false))
        }
    }

    @Test
    fun `an unlisted compressed WAV tag records no codec, so it stays as at base`() {
        assertNull(WavExtractor.codecName(WavExtractor.parseFmt(fmt(0x0055))))
    }

    // ── AIFF / AIFF-C ───────────────────────────────────────────────────────────

    /** COMM body: channels, frames, sampleSize, 80-bit 44100, [AIFC: 4CC + empty pstring]. */
    private fun comm(type4cc: String?, bits: Int = 16): ByteArray {
        val rate = byteArrayOf(0x40, 0x0E, 0xAC.toByte(), 0x44, 0, 0, 0, 0, 0, 0) // 44100.0
        val buf = ByteBuffer.allocate(if (type4cc == null) 18 else 24).order(ByteOrder.BIG_ENDIAN)
            .putShort(2).putInt(1_000).putShort(bits.toShort()).put(rate)
        if (type4cc != null) buf.put(type4cc.toByteArray(Charsets.US_ASCII)).put(0).put(0)
        return buf.array()
    }

    @Test
    fun `plain AIFF and PCM-equivalent AIFF-C name PCM by width and byte order`() {
        assertEquals("pcm_s16be", AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFF", comm(null))))
        assertEquals("pcm_s24be", AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFF", comm(null, 24))))
        assertEquals("20 bits ride a 3-byte container", "pcm_s24be", AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFF", comm(null, 20))))
        assertEquals("pcm_s8", AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFF", comm(null, 8))))
        val expected = mapOf("NONE" to "pcm_s16be", "twos" to "pcm_s16be", "sowt" to "pcm_s16le", "fl32" to "pcm_f32be", "fl64" to "pcm_f64be")
        for ((cc, name) in expected) {
            val decoded = AiffMetadataDecoder.decodeComm("AIFC", comm(cc))
            assertNotNull(cc, decoded)
            assertEquals(cc, name, AiffMetadataDecoder.codecName(decoded))
        }
        assertEquals("pcm_u8", AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFC", comm("raw ", 8))))
        assertNull("raw is one-byte only", AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFC", comm("raw ", 16))))
        assertNull(AiffMetadataDecoder.codecName(null))
    }

    @Test
    fun `compressed AIFF-C records its codec and classifies Lossy, an unlisted 4CC none`() {
        val ulaw = AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFC", comm("ulaw")))
        assertEquals("pcm_mulaw", ulaw)
        assertEquals(CodecClass.LOSSY, LosslessContainerOracle.classify("audio/aifc", ulaw, false))
        assertEquals("adpcm_ima_qt", AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFC", comm("ima4"))))
        assertNull(AiffMetadataDecoder.codecName(AiffMetadataDecoder.decodeComm("AIFC", comm("in24"))))
    }

    // ── MP4 ─────────────────────────────────────────────────────────────────────

    @Test
    fun `the MP4 stsd 4CC names the codec in FFmpeg's names`() {
        assertEquals("alac", Mp4Extractor.codecName("alac"))
        assertEquals("aac", Mp4Extractor.codecName("mp4a"))
        assertEquals("flac", Mp4Extractor.codecName("fLaC"))
        assertNull(Mp4Extractor.codecName("mhm1"))
        assertNull(Mp4Extractor.codecName(null))
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classify("audio/mp4", Mp4Extractor.codecName("alac"), false))
        assertEquals(CodecClass.LOSSY, LosslessContainerOracle.classify("audio/mp4", Mp4Extractor.codecName("mp4a"), false))
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classify("audio/mp4", Mp4Extractor.codecName("fLaC"), false))
    }

    // ── FFmpeg probe ────────────────────────────────────────────────────────────

    @Test
    fun `the FFmpeg codec name keeps names the codec table knows and drops every other`() {
        assertEquals("wmalossless", SourceFidelityProbe.sanitizeFfmpegCodecName("wmalossless"))
        assertEquals("aac", SourceFidelityProbe.sanitizeFfmpegCodecName("aac"))
        assertEquals("mp3float", SourceFidelityProbe.sanitizeFfmpegCodecName("mp3float"))
        assertNull("a name the codec table does not know", SourceFidelityProbe.sanitizeFfmpegCodecName("some_future_decoder"))
        assertNull(SourceFidelityProbe.sanitizeFfmpegCodecName("unknown"))
        assertNull(SourceFidelityProbe.sanitizeFfmpegCodecName(""))
        assertNull(SourceFidelityProbe.sanitizeFfmpegCodecName("  "))
        assertNull("append-only field defaults null", FidelityProbeResult(sampleRateHz = 44_100, bitDepth = null).codecName)
    }

    @Test
    fun `the FFmpeg decoders whose names differ from the codec table are renamed to the table's name`() {
        // Rite of the Witnessed Family G2: FFmpeg's DTS decoder is named by its profile first.
        assertEquals("dts", SourceFidelityProbe.sanitizeFfmpegCodecName(com.voxmachinaaudio.player.common.ffmpegTableCodecName("dca", -99)))
        assertEquals("dts_hd_ma", SourceFidelityProbe.sanitizeFfmpegCodecName(com.voxmachinaaudio.player.common.ffmpegTableCodecName("dca", 60)))
        assertEquals("atrac3p", SourceFidelityProbe.sanitizeFfmpegCodecName("atrac3plus"))
        assertEquals("atrac3pal", SourceFidelityProbe.sanitizeFfmpegCodecName("atrac3plusal"))
        assertEquals("amr_nb", SourceFidelityProbe.sanitizeFfmpegCodecName("amrnb"))
        assertEquals("amr_wb", SourceFidelityProbe.sanitizeFfmpegCodecName("amrwb"))
        assertEquals("adpcm_g726", SourceFidelityProbe.sanitizeFfmpegCodecName("g726"))
        assertEquals("adpcm_g726", SourceFidelityProbe.sanitizeFfmpegCodecName("g726le"))
        assertEquals("musepack7", SourceFidelityProbe.sanitizeFfmpegCodecName("mpc7"))
        assertEquals("musepack8", SourceFidelityProbe.sanitizeFfmpegCodecName("mpc8"))
    }
}
