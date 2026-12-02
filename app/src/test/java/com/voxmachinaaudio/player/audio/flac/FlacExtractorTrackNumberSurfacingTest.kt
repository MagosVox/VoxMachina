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

package com.voxmachinaaudio.player.audio.flac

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
 * Path-level proof that [FlacExtractor] surfaces `trackNumber` and `discNumber` from
 * `TRACKNUMBER` / `DISCNUMBER` VorbisComment tags after the Rite of the Ordinal Witness
 * Gate 1 (Free Pass-Through).
 *
 * TA1 (what is tested): The full `FlacExtractor.extract(file, mimeType, ctx)` path is
 * exercised with synthesized FLAC fixtures containing known `TRACKNUMBER` / `DISCNUMBER`
 * tags. Asserts that the resulting [com.voxmachinaaudio.player.data.TrackMetadata]
 * exposes the expected integer values.
 *
 * TA2 (user-observable behavior): A FLAC album with correct track/disc tags now sorts in
 * Cantor Obscura by `(discNumber ?: 1, trackNumber ?: Int.MAX_VALUE)` rather than falling
 * back to filename-stem alphabetic order.
 *
 * TA3 (invariants preserved): O-I1 — adapter surfaces source-struct fields verbatim, no
 * clamping or filtering. O-I8 — TRACKNUMBER=0 is tag-faithful; sorts before track 1.
 *
 * Rite of the Ordinal Witness — Gate 1. P0-Logis path-level-proof closure.
 */
class FlacExtractorTrackNumberSurfacingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val nullCtx = ExtractorContext(
        context = null,
        sourceFidelityProbe = null,
        probeMmr = null,
        probeMmrUri = null,
        readAndDecodeId3v2 = null,
        readAndDecodeId3v2Uri = null,
        probeUriFor = null,
    )

    // ── Fixture helpers ──────────────────────────────────────────────────────────

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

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
        out.write(ascii("fLaC"))
        val si = encodeStreamInfo()
        out.write(buildFlacBlock(0, si, isLast = false))
        out.write(buildFlacBlock(4, buildVcBody(*vcEntries), isLast = true))
        return out.toByteArray()
    }

    // ── Tests ────────────────────────────────────────────────────────────────────

    /**
     * TRACKNUMBER=5, DISCNUMBER=2 → both surfaced from adapter.
     * P0-Logis path-level proof for FlacExtractor.
     */
    @Test
    fun `FLAC TRACKNUMBER and DISCNUMBER are surfaced by adapter`() {
        val f = tmp.newFile("disc2_track5.flac")
        f.writeBytes(buildFlac("TITLE=Test", "ARTIST=Art", "ALBUM=Alb", "DATE=2020", "TRACKNUMBER=5", "DISCNUMBER=2"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals(5, meta.trackNumber)
        assertEquals(2, meta.discNumber)
    }

    /**
     * TRACKNUMBER=0 → 0 in result (tag-faithful; O-I8 named surprise).
     * Cantor's `trackNumber ?: Int.MAX_VALUE` comparator treats 0 < 1, so track-0
     * sorts before track 1. This is intentional; the tag author chose 0.
     */
    @Test
    fun `FLAC TRACKNUMBER=0 is tag-faithful and sorts before track 1`() {
        val f = tmp.newFile("track_zero.flac")
        f.writeBytes(buildFlac("TITLE=Prelude", "TRACKNUMBER=0"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals(0, meta.trackNumber)   // O-I8: 0 < 1 in Cantor comparator — expected
    }

    /**
     * No TRACKNUMBER / DISCNUMBER tags → both null (no fabrication).
     */
    @Test
    fun `FLAC with no TRACKNUMBER tags yields null trackNumber and discNumber`() {
        val f = tmp.newFile("untagged.flac")
        f.writeBytes(buildFlac("TITLE=Untagged", "ARTIST=Art"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertNull(meta.trackNumber)
        assertNull(meta.discNumber)
    }

    /**
     * TRACKNUMBER with denominator format "5/12" → 5 (substringBefore('/') per
     * VorbisCommentDecoder discipline, same as Id3v2FrameDecoder TRCK handling).
     */
    @Test
    fun `FLAC TRACKNUMBER with denominator format parses track part only`() {
        val f = tmp.newFile("denominator.flac")
        f.writeBytes(buildFlac("TITLE=T", "TRACKNUMBER=5/12", "DISCNUMBER=2/3"))
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals(5, meta.trackNumber)
        assertEquals(2, meta.discNumber)
    }
}
