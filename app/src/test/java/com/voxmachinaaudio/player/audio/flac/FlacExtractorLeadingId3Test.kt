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
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Path-level proof that [FlacExtractor] honors a LEADING ID3v2 tag as a fills-nulls-only
 * overlay behind Vorbis Comment — Rite of the Unfurled Banner, Gate C.
 *
 * **Why this test class exists (the two retired [P0]s):** the naive shape would have
 * walked the container at offset 0 and rejected any file with `ID3` at byte 0 before an
 * overlay could ever be built ([P0] #1). This class drives the FULL
 * `FlacExtractor.extract(file, mimeType, ctx)` File-overload path — the converged
 * `buildFromStream` core — exercising I-UB-2(i)/I-UB-3/I-UB-7/I-UB-8. [P0] #2 (the
 * dual-overload trap — the Uri/enrichment overload running dead code) is forced
 * SEPARATELY, by name, at the enrichment boundary in
 * [com.voxmachinaaudio.player.data.MediaAnnalistExtractTagsOnlyLeadingId3Test]
 * (a single "through extract()" forcer here would be the exact ambiguity Gate C's rev5
 * review flagged as insufficient).
 *
 * Rite of the Unfurled Banner — Gate C.
 */
class FlacExtractorLeadingId3Test {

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

    // ── FLAC container fixture helpers (mirrors FlacExtractorTrackNumberSurfacingTest) ──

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

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    /** Builds a valid FLAC container: STREAMINFO + (optional) VORBIS_COMMENT. */
    private fun buildFlacContainer(sampleRate: Int = 44100, vararg vcEntries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("fLaC"))
        val si = encodeStreamInfo(sampleRate)
        if (vcEntries.isEmpty()) {
            out.write(buildFlacBlock(0, si, isLast = true))
        } else {
            out.write(buildFlacBlock(0, si, isLast = false))
            out.write(buildFlacBlock(4, buildVcBody(*vcEntries), isLast = true))
        }
        return out.toByteArray()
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

    /** Valid ID3v2.3 head: "ID3" + ver(3,0) + flags(0) + synchsafe(bodySize) + frames. */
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

    /** A leading ID3v2.3 header carrying a hostile (well-formed-synchsafe but oversized) size. */
    private fun hostileOversizedId3Header(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))
        out.write(0)
        // 0x7F repeated: valid synchsafe encoding (no MSB set), decodes to 0x0FFFFFFF
        // (~268 MiB) — well past Id3v2FrameDecoder.MAX_TAG_BODY_BYTES (16 MiB).
        out.write(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F))
        return out.toByteArray()
    }

    // ── Tests ────────────────────────────────────────────────────────────────────

    /** I-UB-2(i) core: leading TPE2 recovers albumArtist when Vorbis has none. */
    @Test
    fun `leading ID3v2 TPE2 recovers albumArtist when Vorbis has no ALBUMARTIST`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Recovered"))))
        val flac = buildFlacContainer(vcEntries = arrayOf("TITLE=T", "ARTIST=A"))
        val f = tmp.newFile("leading_id3.flac")
        f.writeBytes(id3 + flac)

        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals("Recovered", meta.albumArtist)
        assertEquals("T", meta.title)
    }

    /** I-UB-2(i) negative: no leading tag, no change to behavior. */
    @Test
    fun `no leading ID3v2 tag leaves FLAC extraction unchanged`() {
        val flac = buildFlacContainer(vcEntries = arrayOf("TITLE=T", "ARTIST=A"))
        val f = tmp.newFile("plain.flac")
        f.writeBytes(flac)

        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertNull(meta.albumArtist)
        assertEquals("T", meta.title)
    }

    /** I-UB-3: a present Vorbis albumArtist is never overridden by a leading ID3v2 tag. */
    @Test
    fun `Vorbis ALBUMARTIST wins over leading ID3v2 TPE2`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Wrong"))))
        val flac = buildFlacContainer(vcEntries = arrayOf("TITLE=T", "ALBUMARTIST=Real"))
        val f = tmp.newFile("both_present.flac")
        f.writeBytes(id3 + flac)

        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals("Real", meta.albumArtist)
    }

    /** I-UB-3 (second cell): leading tag fills when Vorbis's albumArtist is absent. */
    @Test
    fun `leading ID3v2 TPE2 fills when Vorbis ALBUMARTIST absent`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Recovered"))))
        val flac = buildFlacContainer(vcEntries = arrayOf("TITLE=T"))
        val f = tmp.newFile("fill_only.flac")
        f.writeBytes(id3 + flac)

        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals("Recovered", meta.albumArtist)
    }

    /** I-UB-7: hostile/oversized synchsafe size — tag declined, no crash, no unbounded alloc. */
    @Test
    fun `hostile oversized leading ID3v2 size is declined without crash`() {
        val hostile = hostileOversizedId3Header()
        val flac = buildFlacContainer(vcEntries = arrayOf("TITLE=T"))
        val f = tmp.newFile("hostile.flac")
        f.writeBytes(hostile + flac)

        // The declined header's own bytes ("ID3"...) occupy what would have been the
        // container's byte 0 — the walk reads them verbatim (no skip), fails to match
        // `fLaC`, and the extractor gracefully falls back. This IS the retained,
        // pre-rite-identical behavior for a hostile/malformed leading tag: no crash,
        // no unbounded allocation, no corrupted walk.
        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertNull(meta.title)
        assertNull(meta.albumArtist)
    }

    /** I-UB-8: minimal ID3+fLaC fixture — walk still finds fLaC and parses STREAMINFO. */
    @Test
    fun `leading-tag skip preserves the container stream for STREAMINFO parsing`() {
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Recovered"))))
        val flac = buildFlacContainer(sampleRate = 48000)
        val f = tmp.newFile("streaminfo_after_skip.flac")
        f.writeBytes(id3 + flac)

        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)
        assertEquals(48000, meta.sampleRate)
        assertEquals("Recovered", meta.albumArtist)
    }

    // ── PICTURE-block fixture helper (mirrors FlacMetadataBlockWalkerTest.pictureBlockStructured) ──

    /**
     * Builds a FLAC §7.3.7 structured PICTURE block BODY (not including the outer
     * block header) — pictureType(4) + mimeLen+mime(4+N) + descLen+desc(4+0) +
     * width/height/depth/colors(16) + imageDataLen+imageBytes(4+K).
     */
    private fun buildPictureBody(imageBytes: ByteArray, mime: String = "image/jpeg", pictureType: Int = 3): ByteArray {
        val mimeB = mime.toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream()
        out.write(be4(pictureType))
        out.write(be4(mimeB.size)); out.write(mimeB)
        out.write(be4(0))  // no description
        out.write(ByteArray(16))  // width+height+depth+colors, all zero
        out.write(be4(imageBytes.size)); out.write(imageBytes)
        return out.toByteArray()
    }

    /** Builds a full FLAC container: STREAMINFO + VORBIS_COMMENT + a structured PICTURE block. */
    private fun buildFlacContainerWithPicture(imageBytes: ByteArray, vararg vcEntries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("fLaC"))
        out.write(buildFlacBlock(0, encodeStreamInfo(), isLast = false))
        out.write(buildFlacBlock(4, buildVcBody(*vcEntries), isLast = false))
        out.write(buildFlacBlock(6, buildPictureBody(imageBytes), isLast = true))
        return out.toByteArray()
    }

    /**
     * The offset-seam proof (Gate C reachability gap): a FLAC carrying BOTH a leading
     * ID3v2 tag AND an embedded PICTURE block. [FlacMetadataBlockWalker.walk]'s
     * `fileOffset` param threads `id3?.skippedBytes` into `pictureFileOffset`
     * (`FlacMetadataBlockWalker.kt:353`, consumed at `FlacExtractor.kt` ~:183). Four
     * auditors traced the arithmetic correct; this proves it by EXECUTION — reading the
     * actual bytes at the reported offset back out of the real file, and confirming the
     * with/without-leading-tag delta equals exactly `skippedBytes`.
     */
    @Test
    fun `leading ID3v2 plus embedded PICTURE — pictureFileOffset correctly threads skippedBytes`() {
        val imagePayload = ByteArray(32) { (it + 1).toByte() }  // distinctive, non-zero payload

        // ── With leading ID3 tag ──
        val id3 = id3v2Head(listOf(id3v23Frame("TPE2", textBody("Recovered"))))
        val flacWithTag = buildFlacContainerWithPicture(imagePayload, "TITLE=T")
        val fWithTag = tmp.newFile("leading_id3_with_picture.flac")
        fWithTag.writeBytes(id3 + flacWithTag)

        val metaWithTag = FlacExtractor.extract(fWithTag, "audio/flac", nullCtx)

        // Fallback fired: ID3 TPE2 fills the absent Vorbis ALBUMARTIST.
        assertEquals("Recovered", metaWithTag.albumArtist)

        // The picture offset must be non-null and must point at the ACTUAL image bytes
        // in the real file — the strongest proof: read them back and compare.
        val offsetWithTag = metaWithTag.apicOffset
        val sizeWithTag = metaWithTag.apicSize
        org.junit.Assert.assertNotNull("apicOffset must be non-null for a leading-ID3 FLAC with a PICTURE block", offsetWithTag)
        org.junit.Assert.assertNotNull("apicSize must be non-null", sizeWithTag)
        assertEquals(32, sizeWithTag)

        val readBackWithTag = java.io.RandomAccessFile(fWithTag, "r").use { raf ->
            raf.seek(offsetWithTag!!)
            val buf = ByteArray(sizeWithTag!!)
            raf.readFully(buf)
            buf
        }
        Assert.assertArrayEquals(
            "bytes at the reported pictureFileOffset must equal the PICTURE body written — " +
                "if skippedBytes were NOT threaded into the offset, this read would land " +
                "inside the ID3 tag or upstream of the real image bytes",
            imagePayload,
            readBackWithTag,
        )

        // ── Control: the SAME FLAC WITHOUT the leading ID3 tag ──
        val flacNoTag = buildFlacContainerWithPicture(imagePayload, "TITLE=T")
        val fNoTag = tmp.newFile("no_id3_with_picture.flac")
        fNoTag.writeBytes(flacNoTag)

        val metaNoTag = FlacExtractor.extract(fNoTag, "audio/flac", nullCtx)
        assertNull(metaNoTag.albumArtist)  // no ID3 overlay this time
        val offsetNoTag = metaNoTag.apicOffset
        val sizeNoTag = metaNoTag.apicSize
        org.junit.Assert.assertNotNull("apicOffset must be non-null for the no-tag control", offsetNoTag)
        assertEquals(32, sizeNoTag)

        val readBackNoTag = java.io.RandomAccessFile(fNoTag, "r").use { raf ->
            raf.seek(offsetNoTag!!)
            val buf = ByteArray(sizeNoTag!!)
            raf.readFully(buf)
            buf
        }
        Assert.assertArrayEquals(
            "control (no leading tag) picture bytes must also read back correctly",
            imagePayload,
            readBackNoTag,
        )

        // The delta between the two offsets must equal exactly the leading tag's
        // consumed byte count (10-byte header + synchsafe body size) — proving
        // fileOffset = id3.skippedBytes is threaded, not dropped or double-counted.
        assertEquals(id3.size.toLong(), offsetWithTag!! - offsetNoTag!!)
    }

    /**
     * I-UB-7/truncated-body companion: a leading ID3v2 header declaring a body size
     * larger than the bytes actually available before EOF, with NO valid container
     * (`fLaC`) following. Proves [LeadingId3Detector]'s truncated-body decline
     * (`LeadingId3Detector.kt:145-151`) fails closed — no crash, graceful fallback
     * shape — when the corrupted stream can't even be walked afterward.
     */
    @Test
    fun `truncated leading-tag body declines gracefully with no crash`() {
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))
        out.write(0)
        // Declares a 1000-byte body via valid synchsafe encoding...
        out.write(synchsafe4(1000))
        // ...but only 5 bytes actually follow before EOF. No fLaC magic anywhere.
        out.write(ByteArray(5) { 0x42 })
        val f = tmp.newFile("truncated_leading_tag.flac")
        f.writeBytes(out.toByteArray())

        val meta = FlacExtractor.extract(f, "audio/flac", nullCtx)

        // Graceful fallback shape (nicheFallback): no crash, no exception propagated,
        // and no fabricated tag data.
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.albumArtist)
        assertEquals(0L, meta.durationMs)
        assertEquals("audio/flac", meta.mimeType)
    }
}
