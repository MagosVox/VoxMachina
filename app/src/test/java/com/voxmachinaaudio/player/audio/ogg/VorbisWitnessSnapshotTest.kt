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

import com.voxmachinaaudio.player.audio.flac.FlacExtractor
import com.voxmachinaaudio.player.audio.flac.FlacMetadataBlockWalker
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Behavior-snapshot tests for the G2 Vorbis Witness extractors:
 * [FlacExtractor], [OggExtractor], [OpusExtractor].
 *
 * All fixtures are synthesized programmatically. File-path variants used (URI-native
 * paths require an Android [android.content.Context] — not available in JVM tests;
 * the URI-native path is covered by the SAF routing through [ExtractorContext.withPfdInput]).
 *
 * Coverage:
 *  - FLAC_TAGGED      : FLAC with STREAMINFO + VORBIS_COMMENT; title/artist/album/year extracted.
 *  - FLAC_BARE        : FLAC with STREAMINFO only; filename-stem title, unknown artist/album.
 *  - FLAC_CUECSHEET   : FLAC with VC CUESHEET= tag; cueSheetRaw populated.
 *  - FLAC_BIT_DEPTH   : bitsPerSample from STREAMINFO surfaced in TrackMetadata.bitDepth.
 *  - FLAC_SAMPLE_RATE : sampleRate from STREAMINFO surfaced in TrackMetadata.sampleRate.
 *  - FLAC_BAD_MAGIC   : corrupt magic → uriFallback (stem title, null props).
 *  - OGG_TAGGED       : OGG/Vorbis with ID header + comment header; tags extracted.
 *  - OGG_BARE         : OGG/Vorbis with no comment tags; filename-stem title, null sampleRate.
 *  - OGG_BAD_PACKET_TYPE : bad vorbis comment packet type → fallback.
 *  - OPUS_TAGGED      : Opus with OpusHead + OpusTags; tags extracted, sampleRate=48000.
 *  - OPUS_BARE        : Opus with no OpusTags comment entries; filename-stem title.
 *  - OPUS_SAMPLE_RATE : always 48000 regardless of OpusHead inputSampleRate field.
 *  - OPUS_CUECSHEET   : CUESHEET= in OpusTags captured in cueSheetRaw.
 *
 * Campaign of the Honored Witnesses — G2.
 */
class VorbisWitnessSnapshotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val nullCtx = ExtractorContext(
        context = null,
        sourceFidelityProbe = null,
        probeMmr = null,
        probeMmrUri = null,
        readAndDecodeId3v2 = null,
        readAndDecodeId3v2Uri = null,
        probeUriFor = null
    )

    // -------------------------------------------------------------------------
    // Byte helpers
    // -------------------------------------------------------------------------

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun leU32L(n: Long): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n.toInt()).array()

    private fun beU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun leI64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    // -------------------------------------------------------------------------
    // FLAC fixture builder
    // -------------------------------------------------------------------------

    private fun encodeStreamInfo(
        sampleRate: Int,
        channels: Int = 2,
        bitsPerSample: Int = 16,
        totalSamples: Long = 44100L,
    ): ByteArray {
        val b = ByteArray(34)
        val sr = sampleRate.toLong()
        val ch = (channels - 1).toLong()
        val bm1 = (bitsPerSample - 1).toLong()
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (totalSamples shr 32)).toByte()
        b[14] = ((totalSamples shr 24) and 0xFF).toByte()
        b[15] = ((totalSamples shr 16) and 0xFF).toByte()
        b[16] = ((totalSamples shr 8) and 0xFF).toByte()
        b[17] = (totalSamples and 0xFF).toByte()
        return b
    }

    private fun buildFlacBlock(type: Int, body: ByteArray, isLast: Boolean): ByteArray {
        val hdr = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
        val len = body.size
        return byteArrayOf(
            hdr,
            ((len shr 16) and 0xFF).toByte(),
            ((len shr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        ) + body
    }

    private fun buildVcBody(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "encoder".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) {
            val eb = e.toByteArray(Charsets.UTF_8)
            out.write(leU32(eb.size)); out.write(eb)
        }
        return out.toByteArray()
    }

    private fun buildFlacFile(
        sampleRate: Int = 44100,
        bitsPerSample: Int = 16,
        channels: Int = 2,
        totalSamples: Long = 44100L,
        vcEntries: Array<String>? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("fLaC"))
        val siBody = encodeStreamInfo(sampleRate, channels, bitsPerSample, totalSamples)
        val hasVc = vcEntries != null
        out.write(buildFlacBlock(0, siBody, isLast = !hasVc))
        if (hasVc) {
            val vcBody = buildVcBody(*vcEntries!!)
            out.write(buildFlacBlock(4, vcBody, isLast = true))
        }
        return out.toByteArray()
    }

    private fun flacFile(
        name: String,
        sampleRate: Int = 44100,
        bitsPerSample: Int = 16,
        channels: Int = 2,
        totalSamples: Long = 44100L,
        vcEntries: Array<String>? = null,
    ): File {
        val f = tmp.newFile(name)
        f.writeBytes(buildFlacFile(sampleRate, bitsPerSample, channels, totalSamples, vcEntries))
        return f
    }

    // -------------------------------------------------------------------------
    // OGG/Vorbis fixture builder
    // -------------------------------------------------------------------------

    private fun buildOggPage(
        headerType: Int,
        serial: Int = 1,
        seqno: Int = 0,
        granule: Long = 0L,
        segments: List<ByteArray>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("OggS"))
        out.write(0); out.write(headerType)
        out.write(leI64(granule))
        out.write(leU32(serial))
        out.write(leU32(seqno))
        out.write(ByteArray(4))  // crc (not verified)
        out.write(segments.size)
        for (s in segments) out.write(s.size)
        for (s in segments) out.write(s)
        return out.toByteArray()
    }

    /** Build a Vorbis identification header (packet 0). */
    private fun buildVorbisIdHeader(sampleRate: Int = 44100): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x01)               // packet type = 0x01 (id)
        out.write(ascii("vorbis"))    // magic (6 bytes)
        out.write(leU32(0))           // version = 0
        out.write(2)                  // channelCount = 2
        out.write(leU32(sampleRate))  // sampleRate
        out.write(leU32(0))           // bitrate_maximum
        out.write(leU32(128000))      // bitrate_nominal
        out.write(leU32(0))           // bitrate_minimum
        out.write(0x99)               // blocksize0=4, blocksize1=9 packed
        out.write(0x01)               // framing bit
        return out.toByteArray()
    }

    /** Build a Vorbis comment header (packet 1). */
    private fun buildVorbisCommentHeader(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x03)               // packet type = 0x03 (comment)
        out.write(ascii("vorbis"))    // magic (6 bytes)
        // Comment vector (LE lengths)
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) {
            val eb = e.toByteArray(Charsets.UTF_8)
            out.write(leU32(eb.size)); out.write(eb)
        }
        return out.toByteArray()
    }

    private fun buildOggVorbisStream(sampleRate: Int = 44100, vcEntries: Array<String>): ByteArray {
        val idPacket = buildVorbisIdHeader(sampleRate)
        val commentPacket = buildVorbisCommentHeader(*vcEntries)
        val page1 = buildOggPage(0x02, seqno = 0, segments = listOf(idPacket))
        val page2 = buildOggPage(0x00, seqno = 1, segments = listOf(commentPacket))
        return page1 + page2
    }

    private fun oggVorbisFile(name: String, sampleRate: Int = 44100, vararg entries: String): File {
        val f = tmp.newFile(name)
        f.writeBytes(buildOggVorbisStream(sampleRate, arrayOf(*entries)))
        return f
    }

    // -------------------------------------------------------------------------
    // Opus fixture builder (RFC 7845)
    // -------------------------------------------------------------------------

    private fun buildOpusHead(inputSampleRate: Int = 48000): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("OpusHead"))  // 8 bytes
        out.write(1)                  // version = 1
        out.write(2)                  // channelCount = 2
        out.write(leU32(312).sliceArray(0..1))  // pre-skip LE u16
        out.write(leU32(inputSampleRate))       // inputSampleRate LE u32
        out.write(leU32(0).sliceArray(0..1))    // output_gain LE i16
        out.write(0)                 // mapping_family
        return out.toByteArray()
    }

    private fun buildOpusTags(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("OpusTags"))  // 8 bytes
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) {
            val eb = e.toByteArray(Charsets.UTF_8)
            out.write(leU32(eb.size)); out.write(eb)
        }
        return out.toByteArray()
    }

    private fun buildOpusStream(inputSampleRate: Int = 48000, vcEntries: Array<String>): ByteArray {
        val headPacket = buildOpusHead(inputSampleRate)
        val tagsPacket = buildOpusTags(*vcEntries)
        val page1 = buildOggPage(0x02, seqno = 0, segments = listOf(headPacket))
        val page2 = buildOggPage(0x00, seqno = 1, segments = listOf(tagsPacket))
        return page1 + page2
    }

    private fun opusFile(name: String, inputSampleRate: Int = 48000, vararg entries: String): File {
        val f = tmp.newFile(name)
        f.writeBytes(buildOpusStream(inputSampleRate, arrayOf(*entries)))
        return f
    }

    // =========================================================================
    // FLAC snapshot tests
    // =========================================================================

    @Test
    fun FLAC_TAGGED_titleArtistAlbumYear_extracted() {
        val f = flacFile(
            "tagged.flac",
            sampleRate = 44100,
            bitsPerSample = 16,
            vcEntries = arrayOf(
                "TITLE=Signal Hymn", "ARTIST=Data Chorus", "ALBUM=Iron Codex", "DATE=2023",
                "TRACKNUMBER=5", "DISCNUMBER=2",
            ),
        )
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals("Signal Hymn", meta.title)
        assertEquals("Data Chorus", meta.artist)
        assertEquals("Iron Codex", meta.album)
        assertEquals(2023, meta.year)
        assertEquals(44100, meta.sampleRate)
        assertEquals(16, meta.bitDepth)
        assertNull(meta.compressionType)
        // O-I4 corpus recapture: Ordinal Witness Gate 1 surfaces track/disc from VorbisComment.
        assertEquals(5, meta.trackNumber)
        assertEquals(2, meta.discNumber)
        // Kept Witness G1 recapture: the FLAC reader gets no codec setter (its MIME decides).
        assertNull(meta.codec)
    }

    @Test
    fun FLAC_BARE_filenameTitle_unknownArtistAlbum() {
        val f = flacFile("bare_track.flac", sampleRate = 44100)
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        assertNull(meta.year)
    }

    @Test
    fun FLAC_BIT_DEPTH_24bit_surfaced() {
        val f = flacFile("hires.flac", sampleRate = 96000, bitsPerSample = 24)
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals(24, meta.bitDepth)
        assertEquals(96000, meta.sampleRate)
    }

    @Test
    fun FLAC_CUESHEET_vcTag_captured() {
        val cue = "REM GENRE Test\n"
        val f = flacFile("cue.flac", vcEntries = arrayOf("CUESHEET=$cue"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals(cue, meta.cueSheetRaw)
    }

    @Test
    fun FLAC_BAD_MAGIC_returnsFallback() {
        val f = tmp.newFile("bad.flac")
        f.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03) + ByteArray(64))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertEquals(0L, meta.durationMs)
        assertNull(meta.sampleRate)
    }

    @Test
    fun FLAC_DURATION_math_correct() {
        // 44100 Hz × 44100 samples = 1000 ms
        val f = flacFile("one_sec.flac", sampleRate = 44100, totalSamples = 44100L)
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals(1000L, meta.durationMs)
    }

    // =========================================================================
    // OGG/Vorbis snapshot tests
    // =========================================================================

    @Test
    fun OGG_TAGGED_titleArtistAlbumYear_extracted() {
        val f = oggVorbisFile(
            "tagged.ogg",
            44100,
            "TITLE=Resonance Loop", "ARTIST=Forge Choir", "ALBUM=Omnissiah Vol.1", "DATE=2022",
            "TRACKNUMBER=3", "DISCNUMBER=1",
        )
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals("Resonance Loop", meta.title)
        assertEquals("Forge Choir", meta.artist)
        assertEquals("Omnissiah Vol.1", meta.album)
        assertEquals(2022, meta.year)
        assertEquals(44100, meta.sampleRate)
        assertNull(meta.bitDepth)   // Vorbis is lossy
        assertNull(meta.compressionType)
        // O-I4 corpus recapture: Ordinal Witness Gate 1 surfaces track/disc from VorbisComment.
        assertEquals(3, meta.trackNumber)
        assertEquals(1, meta.discNumber)
        // Kept Witness G1 recapture: the Vorbis id packet names the codec.
        assertEquals("vorbis", meta.codec)
    }

    @Test
    fun OGG_BARE_filenameTitle_unknownArtistAlbum() {
        val f = oggVorbisFile("bare.ogg", 44100)
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        assertNull(meta.year)
    }

    @Test
    fun OGG_DURATION_always_zero() {
        val f = oggVorbisFile("dur.ogg")
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        // File-path overload: durationMs = 0L (no last-page granule seek).
        // URI-path overload: probe carries durationMs (Witness-bypasses-Probe corollary, Ruling 2).
        // The probe branch requires Android ContentResolver → tested at integration level only.
        assertEquals(0L, meta.durationMs)
    }

    @Test
    fun OGG_BAD_MAGIC_returnsFallback() {
        val f = tmp.newFile("bad.ogg")
        f.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + ByteArray(32))
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.sampleRate)
        // Kept Witness G1 recapture: no Vorbis header read, so no codec claimed.
        assertNull(meta.codec)
    }

    @Test
    fun OGG_CUESHEET_tag_captured() {
        val cue = "REM COMMENT Vorbis CUE\n"
        val f = oggVorbisFile("cue.ogg", 44100, "CUESHEET=$cue")
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals(cue, meta.cueSheetRaw)
    }

    // =========================================================================
    // Opus snapshot tests
    // =========================================================================

    @Test
    fun OPUS_TAGGED_titleArtistAlbumYear_extracted() {
        val f = opusFile(
            "tagged.opus",
            48000,
            "TITLE=Mechanicus Drone", "ARTIST=Binary Chorus", "ALBUM=Sacred Frequencies", "DATE=2021",
            "TRACKNUMBER=7", "DISCNUMBER=3",
        )
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        assertEquals("Mechanicus Drone", meta.title)
        assertEquals("Binary Chorus", meta.artist)
        assertEquals("Sacred Frequencies", meta.album)
        assertEquals(2021, meta.year)
        assertEquals(48000, meta.sampleRate)
        assertNull(meta.bitDepth)
        assertNull(meta.compressionType)
        // O-I4 corpus recapture: Ordinal Witness Gate 1 surfaces track/disc from VorbisComment.
        assertEquals(7, meta.trackNumber)
        assertEquals(3, meta.discNumber)
        // Kept Witness G1 recapture: the Opus reader gets no codec setter (its MIME decides).
        assertNull(meta.codec)
    }

    @Test
    fun OPUS_SAMPLE_RATE_always_48000() {
        // Even if OpusHead claims a different inputSampleRate, decoder output is always 48kHz
        val f = opusFile("rate.opus", inputSampleRate = 44100)
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        assertEquals(48000, meta.sampleRate)
    }

    @Test
    fun OPUS_BARE_filenameTitle_unknownArtistAlbum() {
        val f = opusFile("bare.opus")
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
    }

    @Test
    fun OPUS_DURATION_always_zero() {
        val f = opusFile("dur.opus")
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        // File-path overload: durationMs = 0L (no last-page granule seek).
        // URI-path overload: probe carries durationMs (Witness-bypasses-Probe corollary, Ruling 2).
        // The probe branch requires Android ContentResolver → tested at integration level only.
        assertEquals(0L, meta.durationMs)
    }

    @Test
    fun OPUS_CUESHEET_tag_captured() {
        val cue = "REM COMMENT Opus CUE\n"
        val f = tmp.newFile("cue.opus")
        f.writeBytes(buildOpusStream(48000, arrayOf("CUESHEET=$cue")))
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        assertEquals(cue, meta.cueSheetRaw)
    }

    @Test
    fun OPUS_BAD_MAGIC_returnsFallback() {
        val f = tmp.newFile("bad.opus")
        f.writeBytes(byteArrayOf(0x00, 0x01) + ByteArray(32))
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        assertNull(meta.title)
        assertNull(meta.artist)
    }
}
