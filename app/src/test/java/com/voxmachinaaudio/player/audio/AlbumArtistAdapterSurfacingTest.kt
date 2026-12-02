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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.aiff.AiffExtractor
import com.voxmachinaaudio.player.audio.dsd.DffExtractor
import com.voxmachinaaudio.player.audio.dsd.DsfExtractor
import com.voxmachinaaudio.player.audio.flac.FlacExtractor
import com.voxmachinaaudio.player.audio.mp3.Mp3Extractor
import com.voxmachinaaudio.player.audio.ogg.OggExtractor
import com.voxmachinaaudio.player.audio.ogg.OpusExtractor
import com.voxmachinaaudio.player.audio.wav.WavExtractor
import com.voxmachinaaudio.player.data.Id3v2Tags
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Path-level proof that all 8 extractor adapter sites surface `albumArtist` correctly
 * after the Rite of the Album's Banner.
 *
 * Coverage — all 8 adapter sites exercised in this file:
 *  - **Site #1** — [Mp3Extractor] ID3v2 path (TPE2 frame via `decodeFromBuffers`).
 *  - **Site #2** — [FlacExtractor] Vorbis Comment path (ALBUMARTIST tag via full fixture).
 *  - **Site #3** — [OggExtractor] Vorbis Comment path (ALBUMARTIST tag via full fixture).
 *  - **Site #4** — [OpusExtractor] Vorbis Comment path (ALBUMARTIST tag via full fixture).
 *  - **Site #5** — [WavExtractor] ID3v2 path (TPE2 via `buildMetadata` internal API).
 *  - **Site #6** — [AiffExtractor] ID3v2 path (TPE2 via `buildMetadata` internal API).
 *  - **Site #7** — [DsfExtractor] ID3v2 path (TPE2 via mock-lambda, mirrors
 *    [com.voxmachinaaudio.player.audio.dsd.DsfExtractorDiscNumberSurfacingTest] pattern).
 *  - **Site #8** — [DffExtractor] ID3v2 path (TPE2 via mock-lambda, mirrors
 *    [com.voxmachinaaudio.player.audio.dsd.DffExtractorDiscNumberSurfacingTest] pattern).
 *
 * All sites verified positive (albumArtist surfaces) + negative (null when tag absent).
 * The mock-lambda approach for DSF/DFF injects a pre-built [Id3v2Tags] without requiring
 * byte-level ID3v2 synthesis — identical pattern to the established disc-number surfacing
 * tests in the `audio.dsd` package.
 *
 * Rite of the Album's Banner — adapter surfacing tests.
 */
class AlbumArtistAdapterSurfacingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── Shared builder helpers ────────────────────────────────────────────────

    private fun synchsafe4(n: Int): ByteArray = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(),
        ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(),
        (n and 0x7F).toByte(),
    )

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total); var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    private fun latin1Frame(id: String, text: String): ByteArray {
        val body = byteArrayOf(0x00) + text.toByteArray(Charsets.ISO_8859_1)
        return concat(id.toByteArray(Charsets.ISO_8859_1), be4(body.size), byteArrayOf(0, 0), body)
    }

    private fun buildId3v23Tag(vararg frames: ByteArray): ByteArray {
        val body = concat(*frames)
        val ss = synchsafe4(body.size)
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00,
            ss[0], ss[1], ss[2], ss[3],
        )
        return concat(header, body)
    }

    private val nullCtx = ExtractorContext(
        context = null,
        sourceFidelityProbe = null,
        probeMmr = null,
        probeMmrUri = null,
        readAndDecodeId3v2 = null,
        readAndDecodeId3v2Uri = null,
        probeUriFor = null,
    )

    // ── FLAC fixture helpers (mirrors FlacExtractorTrackNumberSurfacingTest) ──

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun encodeStreamInfo(sampleRate: Int = 44100): ByteArray {
        val b = ByteArray(34)
        val sr = sampleRate.toLong(); val ch = 1L; val bm1 = 15L; val ts = 44100L
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (ts shr 32)).toByte()
        b[14] = ((ts shr 24) and 0xFF).toByte()
        b[15] = ((ts shr 16) and 0xFF).toByte()
        b[16] = ((ts shr 8) and 0xFF).toByte()
        b[17] = (ts and 0xFF).toByte()
        return b
    }

    private fun buildFlacBlock(type: Int, body: ByteArray, isLast: Boolean): ByteArray {
        val hdr = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
        val len = body.size
        return byteArrayOf(hdr, ((len shr 16) and 0xFF).toByte(), ((len shr 8) and 0xFF).toByte(), (len and 0xFF).toByte()) + body
    }

    private fun buildVcBody(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) { val eb = e.toByteArray(Charsets.UTF_8); out.write(leU32(eb.size)); out.write(eb) }
        return out.toByteArray()
    }

    private fun buildFlac(vararg vcEntries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        val si = encodeStreamInfo()
        out.write(buildFlacBlock(0, si, isLast = false))
        out.write(buildFlacBlock(4, buildVcBody(*vcEntries), isLast = true))
        return out.toByteArray()
    }

    // ── Mock Id3v2Tags helper ─────────────────────────────────────────────────

    private fun mockId3(albumArtist: String? = null, discNumber: Int? = null) = Id3v2Tags(
        title = "Test Track",
        artist = "Track Artist",
        album = "Test Album",
        trackNumber = 1,
        discNumber = discNumber,
        year = 2024,
        picture = null,
        albumArtist = albumArtist,
    )

    // =========================================================================
    // Site #1 — Mp3Extractor ID3v2 path (TPE2)
    // =========================================================================

    @Test
    fun `Site1_Mp3_TPE2_surfaces_albumArtist`() {
        val head = buildId3v23Tag(
            latin1Frame("TIT2", "Title"),
            latin1Frame("TPE1", "Track Artist"),
            latin1Frame("TALB", "Album"),
            latin1Frame("TPE2", "Pink Floyd"),
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head,
            tail = null,
            tailFileOffset = 0L,
            stem = "track",
            mimeType = "audio/mpeg",
            probeResult = null,
        )
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site1_Mp3_absent_TPE2_albumArtist_is_null`() {
        val head = buildId3v23Tag(
            latin1Frame("TIT2", "Title"),
            latin1Frame("TPE1", "Artist"),
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head,
            tail = null,
            tailFileOffset = 0L,
            stem = "track",
            mimeType = "audio/mpeg",
            probeResult = null,
        )
        assertNull("absent TPE2 → null albumArtist (site #1)", meta.albumArtist)
    }

    @Test
    fun `Site1_Mp3_C_I1_genre_null_after_TPE2`() {
        val head = buildId3v23Tag(
            latin1Frame("TPE1", "Artist"),
            latin1Frame("TPE2", "Pink Floyd"),
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head,
            tail = null,
            tailFileOffset = 0L,
            stem = "track",
            mimeType = "audio/mpeg",
            probeResult = null,
        )
        assertEquals("Pink Floyd", meta.albumArtist)
        assertNull("C-I1: genre stays null on ID3v2 adapter (site #1)", meta.genre)
    }

    // =========================================================================
    // Site #2 — FlacExtractor Vorbis Comment path (ALBUMARTIST)
    // =========================================================================

    @Test
    fun `Site2_Flac_ALBUMARTIST_surfaces_albumArtist`() {
        val f = tmp.newFile("albumartist.flac")
        f.writeBytes(buildFlac("TITLE=Test", "ARTIST=Track Artist", "ALBUMARTIST=Pink Floyd"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site2_Flac_absent_ALBUMARTIST_albumArtist_is_null`() {
        val f = tmp.newFile("noalbumartist.flac")
        f.writeBytes(buildFlac("TITLE=T", "ARTIST=A"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertNull("absent ALBUMARTIST → null albumArtist (site #2)", meta.albumArtist)
    }

    @Test
    fun `Site2_Flac_C_I1_genre_null_after_ALBUMARTIST`() {
        val f = tmp.newFile("genrecheck.flac")
        f.writeBytes(buildFlac("ALBUMARTIST=Pink Floyd", "TITLE=T"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals("Pink Floyd", meta.albumArtist)
        assertNull("C-I1: genre stays null on Vorbis adapter (site #2)", meta.genre)
    }

    // =========================================================================
    // Site #5 — WavExtractor ID3v2 path (TPE2 via buildMetadata internal API)
    // =========================================================================

    @Test
    fun `Site5_Wav_TPE2_surfaces_albumArtist_via_buildMetadata`() {
        val id3 = mockId3(albumArtist = "Pink Floyd")
        val meta = WavExtractor.buildMetadata(
            stem = "track",
            mimeType = "audio/wav",
            info = null,
            id3 = id3,
            id3ChunkAbsOffset = null,
            sampleRate = 44100,
            bitDepth = 16,
            durationMs = 60_000L,
        )
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site5_Wav_absent_TPE2_albumArtist_is_null`() {
        val id3 = mockId3(albumArtist = null)
        val meta = WavExtractor.buildMetadata(
            stem = "track",
            mimeType = "audio/wav",
            info = null,
            id3 = id3,
            id3ChunkAbsOffset = null,
            sampleRate = 44100,
            bitDepth = 16,
            durationMs = 60_000L,
        )
        assertNull("absent TPE2 → null albumArtist (site #5)", meta.albumArtist)
    }

    // =========================================================================
    // Site #6 — AiffExtractor ID3v2 path (TPE2 via buildMetadata internal API)
    // =========================================================================

    @Test
    fun `Site6_Aiff_TPE2_surfaces_albumArtist_via_buildMetadata`() {
        val id3 = mockId3(albumArtist = "Pink Floyd")
        val meta = AiffExtractor.buildMetadata(
            stem = "track",
            mimeType = "audio/aiff",
            tags = null,
            id3 = id3,
            id3ChunkAbsOffset = null,
            sampleRate = 44100,
            bitDepth = 16,
            durationMs = 60_000L,
        )
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site6_Aiff_absent_TPE2_albumArtist_is_null`() {
        val id3 = mockId3(albumArtist = null)
        val meta = AiffExtractor.buildMetadata(
            stem = "track",
            mimeType = "audio/aiff",
            tags = null,
            id3 = id3,
            id3ChunkAbsOffset = null,
            sampleRate = 44100,
            bitDepth = 16,
            durationMs = 60_000L,
        )
        assertNull("absent TPE2 → null albumArtist (site #6)", meta.albumArtist)
    }

    // ── OGG/Opus fixture helpers ──────────────────────────────────────────────

    private fun leI64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun buildOggPage(headerType: Int, seqno: Int = 0, granule: Long = 0L, segments: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(Charsets.US_ASCII)); out.write(0); out.write(headerType)
        out.write(leI64(granule)); out.write(leU32(1)); out.write(leU32(seqno))
        out.write(ByteArray(4)); out.write(segments.size)
        for (s in segments) out.write(s.size)
        for (s in segments) out.write(s)
        return out.toByteArray()
    }

    private fun buildVorbisId(sampleRate: Int = 44100): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x01); out.write("vorbis".toByteArray(Charsets.US_ASCII))
        out.write(leU32(0)); out.write(2); out.write(leU32(sampleRate))
        out.write(leU32(0)); out.write(leU32(128000)); out.write(leU32(0))
        out.write(0x99); out.write(0x01)
        return out.toByteArray()
    }

    private fun buildVorbisComment(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x03); out.write("vorbis".toByteArray(Charsets.US_ASCII))
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) { val eb = e.toByteArray(Charsets.UTF_8); out.write(leU32(eb.size)); out.write(eb) }
        return out.toByteArray()
    }

    private fun buildOgg(vararg entries: String): ByteArray {
        val id = buildVorbisId(); val cmt = buildVorbisComment(*entries)
        return buildOggPage(0x02, 0, segments = listOf(id)) +
               buildOggPage(0x00, 1, segments = listOf(cmt))
    }

    private fun buildOpusComment(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OpusTags".toByteArray(Charsets.US_ASCII))
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) { val eb = e.toByteArray(Charsets.UTF_8); out.write(leU32(eb.size)); out.write(eb) }
        return out.toByteArray()
    }

    private fun buildOpusHead(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OpusHead".toByteArray(Charsets.US_ASCII))
        out.write(1); out.write(2)  // version=1, channelCount=2
        out.write(leU32(0).copyOfRange(0, 2))  // preSkip (LE u16)
        out.write(leU32(48000))  // sampleRate
        out.write(byteArrayOf(0, 0, 0))  // outputGain (2 bytes) + mappingFamily (1 byte)
        return out.toByteArray()
    }

    private fun buildOpus(vararg entries: String): ByteArray {
        val head = buildOpusHead(); val cmt = buildOpusComment(*entries)
        return buildOggPage(0x02, 0, segments = listOf(head)) +
               buildOggPage(0x00, 1, segments = listOf(cmt))
    }

    // =========================================================================
    // Site #3 — OggExtractor Vorbis Comment path (ALBUMARTIST)
    // =========================================================================

    @Test
    fun `Site3_Ogg_ALBUMARTIST_surfaces_albumArtist`() {
        val f = tmp.newFile("albumartist.ogg")
        f.writeBytes(buildOgg("TITLE=T", "ARTIST=A", "ALBUMARTIST=Pink Floyd"))
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site3_Ogg_absent_ALBUMARTIST_albumArtist_is_null`() {
        val f = tmp.newFile("noalbumartist.ogg")
        f.writeBytes(buildOgg("TITLE=T", "ARTIST=A"))
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertNull("absent ALBUMARTIST → null albumArtist (site #3)", meta.albumArtist)
    }

    // =========================================================================
    // Site #4 — OpusExtractor Vorbis Comment path (ALBUMARTIST)
    // =========================================================================

    @Test
    fun `Site4_Opus_ALBUMARTIST_surfaces_albumArtist`() {
        val f = tmp.newFile("albumartist.opus")
        f.writeBytes(buildOpus("TITLE=T", "ARTIST=A", "ALBUMARTIST=Pink Floyd"))
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site4_Opus_absent_ALBUMARTIST_albumArtist_is_null`() {
        val f = tmp.newFile("noalbumartist.opus")
        f.writeBytes(buildOpus("TITLE=T", "ARTIST=A"))
        val meta = OpusExtractor.extract(f, "audio/opus", nullCtx)
        assertNull("absent ALBUMARTIST → null albumArtist (site #4)", meta.albumArtist)
    }

    // ── DSF / DFF fixture helpers (mirrors DsfExtractorDiscNumberSurfacingTest pattern) ──

    private fun le8(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun le4(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    /** Minimal DSF fixture with a non-zero metadataOffset pointing at a stub ID3v2 header. */
    private fun buildDsf(): ByteArray {
        val dataPayloadSize = 4096L * 2
        val id3Placeholder = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        val baseSize = 28L + 52L + 12L + dataPayloadSize
        val totalFileSize = baseSize + id3Placeholder.size.toLong()
        val metadataOffset = baseSize
        val out = ByteArrayOutputStream()
        out.write(ascii("DSD ")); out.write(le8(28L)); out.write(le8(totalFileSize)); out.write(le8(metadataOffset))
        out.write(ascii("fmt ")); out.write(le8(52L))
        out.write(le4(1)); out.write(le4(0)); out.write(le4(2)); out.write(le4(2))
        out.write(le4(2_822_400))
        out.write(le4(1))
        out.write(le8(2_822_400L))
        out.write(le4(4096)); out.write(le4(0))
        out.write(ascii("data")); out.write(le8(dataPayloadSize + 12L))
        repeat(dataPayloadSize.toInt()) { out.write(0x00) }
        out.write(id3Placeholder)
        return out.toByteArray()
    }

    private fun beI16(n: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(n.toShort()).array()

    private fun beI32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun beI64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    private fun ByteArrayOutputStream.writeIffChunk(id: String, body: ByteArray) {
        write(ascii(id)); write(beI64(body.size.toLong())); write(body)
        if (body.size % 2 != 0) write(0)
    }

    /** Minimal DFF fixture with an "ID3 " chunk carrying a stub ID3v2 header. */
    private fun buildDff(): ByteArray {
        val id3Body = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        val formBody = ByteArrayOutputStream()
        formBody.write(ascii("DSD "))
        val propBody = ByteArrayOutputStream()
        propBody.write(ascii("SND "))
        propBody.writeIffChunk("FS  ", beI32(2_822_400))
        propBody.writeIffChunk("CHNL", beI16(2))
        propBody.writeIffChunk("CMPR", ascii("DSD "))
        formBody.writeIffChunk("PROP", propBody.toByteArray())
        formBody.writeIffChunk("DSD ", ByteArray(64))
        formBody.writeIffChunk("ID3 ", id3Body)
        val formBodyBytes = formBody.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(ascii("FRM8")); out.write(beI64(formBodyBytes.size.toLong())); out.write(formBodyBytes)
        return out.toByteArray()
    }

    private fun ctxWithMockId3(id3: Id3v2Tags): ExtractorContext = ExtractorContext(
        context = null, sourceFidelityProbe = null, probeMmr = null, probeMmrUri = null,
        readAndDecodeId3v2 = { _, _ -> id3 }, readAndDecodeId3v2Uri = null, probeUriFor = null,
    )

    // =========================================================================
    // Site #7 — DsfExtractor ID3v2 path (TPE2 via mock-lambda)
    // =========================================================================

    @Test
    fun `Site7_Dsf_TPE2_surfaces_albumArtist`() {
        val f = tmp.newFile("albumartist.dsf")
        f.writeBytes(buildDsf())
        val id3 = Id3v2Tags(
            title = "DSF Track", artist = "Track Artist", album = "DSF Album",
            trackNumber = 1, discNumber = null, year = 2023, picture = null,
            albumArtist = "Pink Floyd",
        )
        val meta = DsfExtractor.extract(f, "audio/dsf", ctxWithMockId3(id3))
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site7_Dsf_absent_TPE2_albumArtist_is_null`() {
        val f = tmp.newFile("noalbumartist.dsf")
        f.writeBytes(buildDsf())
        val id3 = Id3v2Tags(
            title = "DSF Track", artist = "Track Artist", album = "DSF Album",
            trackNumber = 1, discNumber = null, year = 2023, picture = null,
            albumArtist = null,
        )
        val meta = DsfExtractor.extract(f, "audio/dsf", ctxWithMockId3(id3))
        assertNull("absent TPE2 → null albumArtist (site #7)", meta.albumArtist)
    }

    // =========================================================================
    // Site #8 — DffExtractor ID3v2 path (TPE2 via mock-lambda)
    // =========================================================================

    @Test
    fun `Site8_Dff_TPE2_surfaces_albumArtist`() {
        val f = tmp.newFile("albumartist.dff")
        f.writeBytes(buildDff())
        val id3 = Id3v2Tags(
            title = "DFF Track", artist = "Track Artist", album = "DFF Album",
            trackNumber = 1, discNumber = null, year = 2023, picture = null,
            albumArtist = "Pink Floyd",
        )
        val meta = DffExtractor.extract(f, "audio/dff", ctxWithMockId3(id3))
        assertEquals("Pink Floyd", meta.albumArtist)
    }

    @Test
    fun `Site8_Dff_absent_TPE2_albumArtist_is_null`() {
        val f = tmp.newFile("noalbumartist.dff")
        f.writeBytes(buildDff())
        val id3 = Id3v2Tags(
            title = "DFF Track", artist = "Track Artist", album = "DFF Album",
            trackNumber = 1, discNumber = null, year = 2023, picture = null,
            albumArtist = null,
        )
        val meta = DffExtractor.extract(f, "audio/dff", ctxWithMockId3(id3))
        assertNull("absent TPE2 → null albumArtist (site #8)", meta.albumArtist)
    }
}
