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
 * Path-level proof that [OggExtractor] surfaces `trackNumber` and `discNumber` from
 * `TRACKNUMBER` / `DISCNUMBER` VorbisComment tags after the Rite of the Ordinal Witness
 * Gate 1 (Free Pass-Through).
 *
 * TA1: Full `OggExtractor.extract(file, mimeType, ctx)` path exercised with synthesized
 * OGG/Vorbis fixtures containing known track/disc tags.
 *
 * TA2: OGG/Vorbis albums with correct track/disc tags now sort correctly in Cantor Obscura.
 *
 * TA3: O-I1 — adapter surfaces fields verbatim. O-I8 — TRACKNUMBER=0 is tag-faithful.
 *
 * Rite of the Ordinal Witness — Gate 1. P0-Logis path-level-proof closure.
 */
class OggExtractorTrackNumberSurfacingTest {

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

    private fun leI64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun buildOggPage(headerType: Int, seqno: Int = 0, granule: Long = 0L, segments: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("OggS")); out.write(0); out.write(headerType)
        out.write(leI64(granule)); out.write(leU32(1)); out.write(leU32(seqno))
        out.write(ByteArray(4)); out.write(segments.size)
        for (s in segments) out.write(s.size)
        for (s in segments) out.write(s)
        return out.toByteArray()
    }

    private fun buildVorbisId(sampleRate: Int = 44100): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x01); out.write(ascii("vorbis"))
        out.write(leU32(0)); out.write(2); out.write(leU32(sampleRate))
        out.write(leU32(0)); out.write(leU32(128000)); out.write(leU32(0))
        out.write(0x99); out.write(0x01)
        return out.toByteArray()
    }

    private fun buildVorbisComment(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x03); out.write(ascii("vorbis"))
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

    // ── Tests ────────────────────────────────────────────────────────────────────

    @Test
    fun `OGG TRACKNUMBER and DISCNUMBER are surfaced by adapter`() {
        val f = tmp.newFile("tagged.ogg")
        f.writeBytes(buildOgg("TITLE=T", "ARTIST=A", "TRACKNUMBER=5", "DISCNUMBER=2"))
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals(5, meta.trackNumber)
        assertEquals(2, meta.discNumber)
    }

    @Test
    fun `OGG TRACKNUMBER=0 is tag-faithful`() {
        val f = tmp.newFile("track_zero.ogg")
        f.writeBytes(buildOgg("TRACKNUMBER=0"))
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals(0, meta.trackNumber)
    }

    @Test
    fun `OGG with no TRACKNUMBER yields null`() {
        val f = tmp.newFile("untagged.ogg")
        f.writeBytes(buildOgg("TITLE=T"))
        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertNull(meta.trackNumber)
        assertNull(meta.discNumber)
    }
}
