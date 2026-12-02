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
 * Path-level proof that [DsfExtractor] surfaces `discNumber` from the ID3v2 TPOS frame
 * after the Rite of the Ordinal Witness Gate 2 (TPOS Extension).
 *
 * Extends the Gate 1 [DsfExtractorId3v2TrackNumberSurfacingTest] pattern: now Id3v2Tags
 * carries `discNumber` (added at Gate 2 to [com.voxmachinaaudio.player.data.Id3v2Tags]),
 * so the mocked lambda can return `discNumber = 2` and the adapter passes it through.
 *
 * TA1: DSF extractor called with a DSF fixture + mock ctx supplying Id3v2Tags with
 * discNumber=2 and trackNumber=7. Both values surface in TrackMetadata.
 *
 * TA2: DSF files with embedded ID3v2 TPOS tags now sort correctly in Cantor Obscura.
 *
 * TA3: O-I1 — adapter surfaces discNumber verbatim (Gate 2 closes the O-I7 gap).
 *
 * Rite of the Ordinal Witness — Gate 2 (TPOS Extension).
 */
class DsfExtractorDiscNumberSurfacingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── DSF fixture builder (with non-zero metadataOffset) ───────────────────────

    private fun le(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun lei32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun lei64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun buildDsfWithId3Offset(sampleRateHz: Int = 2_822_400): ByteArray {
        val dataPayloadSize = 4096L * 2
        val id3Placeholder = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        val baseSize = 28L + 52L + 12L + dataPayloadSize
        val totalFileSize = baseSize + id3Placeholder.size.toLong()
        val metadataOffset = baseSize

        val out = ByteArrayOutputStream()
        out.write(ascii("DSD ")); out.write(le(28L)); out.write(le(totalFileSize)); out.write(le(metadataOffset))
        out.write(ascii("fmt ")); out.write(le(52L))
        out.write(lei32(1)); out.write(lei32(0)); out.write(lei32(2)); out.write(lei32(2))
        out.write(lei32(sampleRateHz))
        out.write(lei32(1))
        out.write(lei64(sampleRateHz.toLong()))
        out.write(lei32(4096)); out.write(lei32(0))
        out.write(ascii("data")); out.write(le(dataPayloadSize + 12L))
        repeat(dataPayloadSize.toInt()) { out.write(0x00) }
        out.write(id3Placeholder)
        return out.toByteArray()
    }

    private fun ctxWithMockId3(id3: Id3v2Tags): ExtractorContext = ExtractorContext(
        context = null, sourceFidelityProbe = null, probeMmr = null, probeMmrUri = null,
        readAndDecodeId3v2 = { _, _ -> id3 }, readAndDecodeId3v2Uri = null, probeUriFor = null,
    )

    // ── Tests ────────────────────────────────────────────────────────────────────

    /**
     * TPOS=2, TRCK=7 in mocked Id3v2Tags → both surfaced in TrackMetadata.
     * Gate 2 closes the O-I7 discNumber gap for DSF.
     */
    @Test
    fun `DSF ID3v2 TPOS is surfaced as discNumber by adapter`() {
        val f = tmp.newFile("disc2.dsf")
        f.writeBytes(buildDsfWithId3Offset())
        val id3 = Id3v2Tags(
            title = "DSF Track", artist = "DSF Artist", album = "DSF Album",
            trackNumber = 7, discNumber = 2, year = 2022, picture = null,
        )
        val meta = DsfExtractor.extract(f, "audio/dsf", ctxWithMockId3(id3))
        assertEquals(7, meta.trackNumber)
        assertEquals(2, meta.discNumber)
    }

    @Test
    fun `DSF ID3v2 with no TPOS yields null discNumber`() {
        val f = tmp.newFile("nodisc.dsf")
        f.writeBytes(buildDsfWithId3Offset())
        val id3 = Id3v2Tags(
            title = "DSF Track", artist = "DSF Artist", album = "DSF Album",
            trackNumber = 7, discNumber = null, year = 2022, picture = null,
        )
        val meta = DsfExtractor.extract(f, "audio/dsf", ctxWithMockId3(id3))
        assertEquals(7, meta.trackNumber)
        assertNull(meta.discNumber)
    }
}
