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
 * Path-level proof that [DffExtractor] surfaces `discNumber` from the ID3v2 TPOS frame
 * after the Rite of the Ordinal Witness Gate 2 (TPOS Extension).
 *
 * Extends the Gate 1 [DffExtractorId3v2TrackNumberSurfacingTest] pattern: now Id3v2Tags
 * carries `discNumber` (added at Gate 2 to [com.voxmachinaaudio.player.data.Id3v2Tags]),
 * so the mocked lambda can return `discNumber = 2` and the adapter passes it through.
 *
 * TA1: DFF extractor called with a DFF fixture + mock ctx supplying Id3v2Tags with
 * discNumber=2 and trackNumber=7. Both values surface in TrackMetadata.
 *
 * TA2: DFF files with embedded ID3v2 TPOS tags now sort correctly in Cantor Obscura.
 *
 * TA3: O-I1 — adapter surfaces discNumber verbatim (Gate 2 closes the O-I7 gap).
 *
 * Rite of the Ordinal Witness — Gate 2 (TPOS Extension).
 */
class DffExtractorDiscNumberSurfacingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── DFF fixture builder (with "ID3 " chunk) ──────────────────────────────────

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

    private fun buildDffWithId3Chunk(): ByteArray {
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

    // ── Tests ────────────────────────────────────────────────────────────────────

    /**
     * TPOS=2, TRCK=7 in mocked Id3v2Tags → both surfaced in TrackMetadata.
     * Gate 2 closes the O-I7 discNumber gap for DFF.
     */
    @Test
    fun `DFF ID3v2 TPOS is surfaced as discNumber by adapter`() {
        val f = tmp.newFile("disc2.dff")
        f.writeBytes(buildDffWithId3Chunk())
        val id3 = Id3v2Tags(
            title = "DFF Track", artist = "DFF Artist", album = "DFF Album",
            trackNumber = 7, discNumber = 2, year = 2021, picture = null,
        )
        val meta = DffExtractor.extract(f, "audio/dff", ctxWithMockId3(id3))
        assertEquals(7, meta.trackNumber)
        assertEquals(2, meta.discNumber)
    }

    @Test
    fun `DFF ID3v2 with no TPOS yields null discNumber`() {
        val f = tmp.newFile("nodisc.dff")
        f.writeBytes(buildDffWithId3Chunk())
        val id3 = Id3v2Tags(
            title = "DFF Track", artist = "DFF Artist", album = "DFF Album",
            trackNumber = 7, discNumber = null, year = 2021, picture = null,
        )
        val meta = DffExtractor.extract(f, "audio/dff", ctxWithMockId3(id3))
        assertEquals(7, meta.trackNumber)
        assertNull(meta.discNumber)
    }
}
