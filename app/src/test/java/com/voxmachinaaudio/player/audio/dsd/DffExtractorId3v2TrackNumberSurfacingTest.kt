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
 * Path-level proof that [DffExtractor] surfaces `trackNumber` from the ID3v2 `TRCK` frame
 * after the Rite of the Ordinal Witness Gate 1 (Free Pass-Through).
 *
 * TA1: Full `DffExtractor.extract(file, mimeType, ctx)` path exercised with a synthesized
 * DFF fixture that carries an "ID3 " top-level IFF chunk so that [DffContainerParser]
 * populates `id3v2ChunkOffset` non-null. The `readAndDecodeId3v2` lambda in [ExtractorContext]
 * is mocked to return a synthetic [Id3v2Tags] with known `trackNumber`. This tests the
 * adapter call-site — the private `toTextWitness()` extension transforms the Id3v2Tags overlay.
 *
 * TA2: DFF files with embedded ID3v2 TRCK tags (Sonore/Tascam encoder convention) now
 * surface trackNumber in Cantor Obscura. discNumber stays null until Gate 2 extends
 * Id3v2Tags with `discNumber: Int?` (O-I7 named structural gap).
 *
 * TA3: O-I1 — adapter surfaces fields verbatim. O-I7 — discNumber gap tested as null
 * to lock in the Gate 1 state.
 *
 * Rite of the Ordinal Witness — Gate 1. P0-Logis path-level-proof closure.
 */
class DffExtractorId3v2TrackNumberSurfacingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── DFF fixture builder with "ID3 " chunk ────────────────────────────────────

    private fun beI16(n: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(n.toShort()).array()

    private fun beI32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun beI64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun ByteArrayOutputStream.writeIffChunk(id: String, body: ByteArray) {
        write(ascii(id)); write(beI64(body.size.toLong())); write(body)
        if (body.size % 2 != 0) write(0)
    }

    /**
     * Build a minimal DFF file with an "ID3 " top-level chunk so that
     * [DffContainerParser] sets `id3v2ChunkOffset` non-null, enabling the
     * extractor's ID3v2 priority arm.
     *
     * ID3 chunk body: minimal valid ID3v2.3 header (10 bytes, zero frame body).
     * Real decoding is mocked via [ExtractorContext.readAndDecodeId3v2].
     */
    private fun buildDffWithId3Chunk(sampleRateHz: Long = 2_822_400L): ByteArray {
        // Minimal valid ID3v2.3 tag (10-byte header only, no frames).
        val id3Body = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00,       // version 2.3, flags=0
            0x00, 0x00, 0x00, 0x00, // synchsafe size = 0 (no frames)
        )

        val formBody = ByteArrayOutputStream()
        formBody.write(ascii("DSD "))  // DSDIFF form type

        // PROP chunk (required): SND  + FS + CHNL + CMPR
        val propBody = ByteArrayOutputStream()
        propBody.write(ascii("SND "))
        propBody.writeIffChunk("FS  ", beI32(sampleRateHz.toInt()))
        propBody.writeIffChunk("CHNL", beI16(2))
        propBody.writeIffChunk("CMPR", ascii("DSD "))
        formBody.writeIffChunk("PROP", propBody.toByteArray())

        // DSD data chunk (minimal)
        formBody.writeIffChunk("DSD ", ByteArray(64))

        // "ID3 " top-level chunk — triggers id3v2ChunkOffset assignment in parser.
        formBody.writeIffChunk("ID3 ", id3Body)

        val formBodyBytes = formBody.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(ascii("FRM8"))
        out.write(beI64(formBodyBytes.size.toLong()))
        out.write(formBodyBytes)
        return out.toByteArray()
    }

    // ── Mock Id3v2Tags factory ───────────────────────────────────────────────────

    private fun mockId3Tags(trackNumber: Int?) = Id3v2Tags(
        title = "DFF Track",
        artist = "DFF Artist",
        album = "DFF Album",
        trackNumber = trackNumber,
        year = 2021,
        picture = null,
    )

    private fun ctxWithMockId3(id3: Id3v2Tags): ExtractorContext = ExtractorContext(
        context = null,
        sourceFidelityProbe = null,
        probeMmr = null,
        probeMmrUri = null,
        readAndDecodeId3v2 = { _, _ -> id3 },
        readAndDecodeId3v2Uri = null,
        probeUriFor = null,
    )

    // ── Tests ────────────────────────────────────────────────────────────────────

    /**
     * TRCK=7 in the mocked Id3v2Tags → trackNumber=7 surfaces in TrackMetadata.
     * discNumber stays null (O-I7 named gap: Id3v2Tags has no discNumber field yet).
     * P0-Logis path-level proof for DffExtractor.
     */
    @Test
    fun `DFF ID3v2 TRCK is surfaced as trackNumber by adapter`() {
        val f = tmp.newFile("track7.dff")
        f.writeBytes(buildDffWithId3Chunk())
        val ctx = ctxWithMockId3(mockId3Tags(trackNumber = 7))
        val meta = DffExtractor.extract(f, "audio/dff", ctx)
        assertEquals(7, meta.trackNumber)
        // O-I7: discNumber stays null until Gate 2 extends Id3v2Tags with discNumber field.
        assertNull(meta.discNumber)
    }

    /**
     * trackNumber=null in the mocked Id3v2Tags → null in TrackMetadata (no fabrication).
     */
    @Test
    fun `DFF ID3v2 with no TRCK yields null trackNumber`() {
        val f = tmp.newFile("notrack.dff")
        f.writeBytes(buildDffWithId3Chunk())
        val ctx = ctxWithMockId3(mockId3Tags(trackNumber = null))
        val meta = DffExtractor.extract(f, "audio/dff", ctx)
        assertNull(meta.trackNumber)
        assertNull(meta.discNumber)
    }
}
