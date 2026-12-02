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

import com.voxmachinaaudio.player.data.Id3v2Picture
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
 * Path-level proof that [DsfExtractor] surfaces `trackNumber` from the ID3v2 `TRCK` frame
 * after the Rite of the Ordinal Witness Gate 1 (Free Pass-Through).
 *
 * TA1: Full `DsfExtractor.extract(file, mimeType, ctx)` path exercised with a synthesized
 * DSF fixture that carries a non-zero `metadataOffset` (so the ID3v2 priority arm fires).
 * The `readAndDecodeId3v2` lambda in [ExtractorContext] is mocked to return a synthetic
 * [Id3v2Tags] with known `trackNumber`. This tests the adapter call-site verbatim — the
 * private `toTextWitness()` extension is what transforms the Id3v2Tags into the overlay.
 *
 * TA2: DSF files with embedded ID3v2 TRCK tags (e.g., Sonore/Tascam encoder variants)
 * now surface trackNumber in Cantor Obscura track listings. discNumber stays null until
 * Gate 2 extends Id3v2Tags with `discNumber: Int?` (O-I7 named structural gap).
 *
 * TA3: O-I1 — adapter surfaces source-struct fields verbatim. O-I7 — discNumber gap
 * explicitly tested as null to lock in the Gate 1 state.
 *
 * Rite of the Ordinal Witness — Gate 1. P0-Logis path-level-proof closure.
 */
class DsfExtractorId3v2TrackNumberSurfacingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── DSF fixture builder ──────────────────────────────────────────────────────

    private fun le(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun lei32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun lei64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    /**
     * Build a minimal DSF with non-zero metadataOffset so that
     * [DsfContainerParser] populates `metadataOffset > 0` and the
     * DSF extractor's ID3v2 priority arm is reached.
     *
     * We embed a trivial 10-byte ID3v2 placeholder at the metadata location
     * (the real decoding is mocked via readAndDecodeId3v2 in the ctx).
     */
    private fun buildDsfWithId3Offset(sampleRateHz: Int = 2_822_400): ByteArray {
        val dataPayloadSize = 4096L * 2
        // Minimal valid ID3v2.3 tag: header only (10 bytes, 0 frame bytes).
        // Magic="ID3" version=03 00 flags=00 synchsafe-size=0000
        val id3Placeholder = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,  // synchsafe size = 0 (no frames; real decode mocked)
        )
        val baseSize = 28L + 52L + 12L + dataPayloadSize
        val totalFileSize = baseSize + id3Placeholder.size.toLong()
        val metadataOffset = baseSize

        val out = ByteArrayOutputStream()
        // DSD chunk: "DSD " + chunkSize(8) + totalFileSize(8) + metadataOffset(8)
        out.write(ascii("DSD ")); out.write(le(28L)); out.write(le(totalFileSize)); out.write(le(metadataOffset))
        // fmt chunk
        out.write(ascii("fmt ")); out.write(le(52L))
        out.write(lei32(1)); out.write(lei32(0)); out.write(lei32(2)); out.write(lei32(2))
        out.write(lei32(sampleRateHz))
        out.write(lei32(1))  // bitsPerSample = 1
        out.write(lei64(sampleRateHz.toLong()))  // sampleCountPerChannel
        out.write(lei32(4096)); out.write(lei32(0))
        // data chunk
        out.write(ascii("data")); out.write(le(dataPayloadSize + 12L))
        repeat(dataPayloadSize.toInt()) { out.write(0x00) }
        // ID3v2 placeholder at metadataOffset
        out.write(id3Placeholder)
        return out.toByteArray()
    }

    // ── Mock Id3v2Tags factory ───────────────────────────────────────────────────

    private fun mockId3Tags(
        title: String = "DSF Track",
        artist: String = "DSF Artist",
        trackNumber: Int? = null,
    ) = Id3v2Tags(
        title = title,
        artist = artist,
        album = "DSF Album",
        trackNumber = trackNumber,
        year = 2022,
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
     * P0-Logis path-level proof for DsfExtractor.
     */
    @Test
    fun `DSF ID3v2 TRCK is surfaced as trackNumber by adapter`() {
        val f = tmp.newFile("track7.dsf")
        f.writeBytes(buildDsfWithId3Offset())
        val ctx = ctxWithMockId3(mockId3Tags(trackNumber = 7))
        val meta = DsfExtractor.extract(f, "audio/dsf", ctx)
        assertEquals(7, meta.trackNumber)
        // O-I7: discNumber stays null until Gate 2 extends Id3v2Tags with discNumber field.
        assertNull(meta.discNumber)
    }

    /**
     * trackNumber=null in the mocked Id3v2Tags → null in TrackMetadata (no fabrication).
     */
    @Test
    fun `DSF ID3v2 with no TRCK yields null trackNumber`() {
        val f = tmp.newFile("notrack.dsf")
        f.writeBytes(buildDsfWithId3Offset())
        val ctx = ctxWithMockId3(mockId3Tags(trackNumber = null))
        val meta = DsfExtractor.extract(f, "audio/dsf", ctx)
        assertNull(meta.trackNumber)
        assertNull(meta.discNumber)
    }
}
