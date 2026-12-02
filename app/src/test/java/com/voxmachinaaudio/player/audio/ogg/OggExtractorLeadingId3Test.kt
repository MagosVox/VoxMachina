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
 * Path-level proof that [OggExtractor] honors a LEADING ID3v2 tag as a
 * fills-nulls-only overlay behind Vorbis Comment — Rite of the Unfurled Banner, Gate C.
 *
 * See [com.voxmachinaaudio.player.audio.flac.FlacExtractorLeadingId3Test] for the
 * two-[P0] rationale this class shares. [P0] #2 (dual-overload trap) is forced
 * separately at the enrichment boundary in
 * [com.voxmachinaaudio.player.data.MediaAnnalistExtractTagsOnlyLeadingId3Test].
 *
 * Rite of the Unfurled Banner — Gate C.
 */
class OggExtractorLeadingId3Test {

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

    // ── OGG container fixture helpers (mirrors OggExtractorTrackNumberSurfacingTest) ──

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

    private fun buildOgg(sampleRate: Int = 44100, vararg entries: String): ByteArray {
        val id = buildVorbisId(sampleRate); val cmt = buildVorbisComment(*entries)
        return buildOggPage(0x02, 0, segments = listOf(id)) +
            buildOggPage(0x00, 1, segments = listOf(cmt))
    }

    // ── ID3v2.3 leading-tag fixture helpers (mirrors Mp3ExtractorTest) ──────────────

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

    private fun id3v23Frame(id: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(be4(body.size))
        out.write(byteArrayOf(0, 0))
        out.write(body)
        return out.toByteArray()
    }

    private fun textBody(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(s.toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    private fun id3v2Head(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))
        out.write(0)
        out.write(synchsafe4(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun hostileOversizedId3Header(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))
        out.write(0)
        out.write(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F))
        return out.toByteArray()
    }

    // ── Tests ────────────────────────────────────────────────────────────────────

    /** I-UB-2(i) core: leading TPE2 recovers albumArtist when Vorbis has none. */
    @Test
    fun `leading ID3v2 TPE2 recovers albumArtist when Vorbis has no ALBUMARTIST`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Recovered"))))
        val ogg = buildOgg(entries = arrayOf("TITLE=T", "ARTIST=A"))
        val f = tmp.newFile("leading_id3.ogg")
        f.writeBytes(id3 + ogg)

        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals("Recovered", meta.albumArtist)
        assertEquals("T", meta.title)
    }

    /** I-UB-2(i) negative: no leading tag, no change to behavior. */
    @Test
    fun `no leading ID3v2 tag leaves OGG extraction unchanged`() {
        val ogg = buildOgg(entries = arrayOf("TITLE=T"))
        val f = tmp.newFile("plain.ogg")
        f.writeBytes(ogg)

        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertNull(meta.albumArtist)
        assertEquals("T", meta.title)
    }

    /** I-UB-3: a present Vorbis albumArtist is never overridden by a leading ID3v2 tag. */
    @Test
    fun `Vorbis ALBUMARTIST wins over leading ID3v2 TPE2`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Wrong"))))
        val ogg = buildOgg(entries = arrayOf("TITLE=T", "ALBUMARTIST=Real"))
        val f = tmp.newFile("both_present.ogg")
        f.writeBytes(id3 + ogg)

        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals("Real", meta.albumArtist)
    }

    /** I-UB-3 (second cell): leading tag fills when Vorbis's albumArtist is absent. */
    @Test
    fun `leading ID3v2 TPE2 fills when Vorbis ALBUMARTIST absent`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Recovered"))))
        val ogg = buildOgg(entries = arrayOf("TITLE=T"))
        val f = tmp.newFile("fill_only.ogg")
        f.writeBytes(id3 + ogg)

        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals("Recovered", meta.albumArtist)
    }

    /** I-UB-7: hostile/oversized synchsafe size — tag declined, no crash, no unbounded alloc. */
    @Test
    fun `hostile oversized leading ID3v2 size is declined without crash`() {
        val hostile = hostileOversizedId3Header()
        val ogg = buildOgg(entries = arrayOf("TITLE=T"))
        val f = tmp.newFile("hostile.ogg")
        f.writeBytes(hostile + ogg)

        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertNull(meta.title)
        assertNull(meta.albumArtist)
    }

    /** I-UB-8: minimal ID3+OggS fixture — walk still finds the Vorbis packets after skip. */
    @Test
    fun `leading-tag skip preserves the container stream for packet parsing`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Recovered"))))
        val ogg = buildOgg(sampleRate = 48000)
        val f = tmp.newFile("packets_after_skip.ogg")
        f.writeBytes(id3 + ogg)

        val meta = OggExtractor.extract(f, "audio/ogg", nullCtx)
        assertEquals(48000, meta.sampleRate)
        assertEquals("Recovered", meta.albumArtist)
    }
}
