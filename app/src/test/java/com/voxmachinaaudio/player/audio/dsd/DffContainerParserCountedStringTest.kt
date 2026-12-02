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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the DSDIFF Counted String + Truncated Form — parser unit tests.
 *
 * Covers T1 (Castles-shape end-to-end), T3-T10, T15 (unknown-size sentinel) per the rite.
 * T2 (no-DIIN regression guard) and T11 (compile-time guard) covered elsewhere.
 *
 * All fixtures hand-synthesized byte vectors per spec §3.6 / §3.7.3 / §3.7.4.
 */
class DffContainerParserCountedStringTest {

    // ── Byte helpers ─────────────────────────────────────────────────────────

    private fun beU64(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()

    private fun beU32(v: Long): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v.toInt()).array()

    private fun beU16(v: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(v.toShort()).array()

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

    private fun iso(s: String): ByteArray = s.toByteArray(Charsets.ISO_8859_1)

    /** Build a chunk: 4-byte id + 8-byte size + body. Pads to even-boundary outside. */
    private fun chunk(id: String, body: ByteArray): ByteArray =
        ascii(id) + beU64(body.size.toLong()) + body

    /** Build a DITI/DIAR/DICT count-prefixed body per §3.7.3/§3.7.4. */
    private fun countPrefixedTextBody(text: String): ByteArray {
        val bytes = iso(text)
        val pad = if ((bytes.size and 1) == 1) ByteArray(1) else ByteArray(0)
        return beU32(bytes.size.toLong()) + bytes + pad
    }

    /**
     * PROP chunk with FS (body=4) / CHNL (body=2) / CMPR (body=4 — compressionType only,
     * no Pascal-name; parser's pascal-length check is gated by `subSize >= 5`). All sub-chunk
     * bodies even-sized, so no encoder pad bytes required inside PROP.
     */
    private fun propChunkUncompressed(sampleRateHz: Long = 2_822_400L, channelCount: Int = 2): ByteArray {
        val propType = ascii("SND ")
        val fs = chunk("FS  ", beU32(sampleRateHz))
        val chnl = chunk("CHNL", beU16(channelCount))
        val cmpr = chunk("CMPR", ascii("DSD "))
        return chunk("PROP", propType + fs + chnl + cmpr)
    }

    /** DSD data chunk: just the 12-byte chunk header + payload bytes. */
    private fun dsdDataChunk(payloadSize: Int): ByteArray =
        chunk("DSD ", ByteArray(payloadSize))

    /**
     * DIIN container holding DITI + DIAR. Per spec §3.7 the DIIN body holds local
     * sub-chunks directly — NO IFF FORM-style 4-byte form-type prefix.
     */
    private fun diinChunk(title: String?, artist: String?): ByteArray {
        val nested = ByteArrayOutputStream().apply {
            if (title != null) write(chunk("DITI", countPrefixedTextBody(title)))
            if (artist != null) write(chunk("DIAR", countPrefixedTextBody(artist)))
        }.toByteArray()
        return chunk("DIIN", nested)
    }

    /**
     * Build one COMT Comment record: 14-byte header per spec §3.6 (`ushort year + uchar
     * month/day/hour/minutes + ushort cmtType + ushort cmtRef + ulong count`) + count
     * text bytes + pad-if-count-odd to keep each Comment even-byte-aligned per §3.6.
     */
    private fun commentRecord(
        year: Int = 2024,
        month: Int = 1,
        day: Int = 1,
        hour: Int = 0,
        minutes: Int = 0,
        cmtType: Int = 0,
        cmtRef: Int = 0,
        text: String,
    ): ByteArray {
        val textBytes = iso(text)
        val pad = if ((textBytes.size and 1) == 1) ByteArray(1) else ByteArray(0)
        return beU16(year) +
            byteArrayOf(month.toByte(), day.toByte(), hour.toByte(), minutes.toByte()) +
            beU16(cmtType) +
            beU16(cmtRef) +
            beU32(textBytes.size.toLong()) +
            textBytes +
            pad
    }

    /** COMT chunk body = u16 numComments + concatenated Comment records. */
    private fun comtChunk(comments: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(beU16(comments.size))
            for (c in comments) write(c)
        }.toByteArray()
        return chunk("COMT", body)
    }

    /**
     * Assemble FRM8 container. `formDataSizeOverride` non-null sets the declared
     * formDataSize independently of the actual body size — used for Bug 2 fixtures.
     */
    private fun buildDff(body: ByteArray, formDataSizeOverride: Long? = null): ByteArray {
        val declared = formDataSizeOverride ?: (body.size.toLong() + 4)
        return ascii("FRM8") + beU64(declared) + ascii("DSD ") + body
    }

    // ── T1 — Castles-shape end-to-end ────────────────────────────────────────

    @Test
    fun `T1 -- Castles-shape over-declared FRM8 + count-prefixed DIIN + COMT album`() {
        val body = propChunkUncompressed() +
            dsdDataChunk(16) +
            diinChunk(title = "Castles Made of Sand", artist = "The Jimi Hendrix Experience") +
            comtChunk(listOf(
                commentRecord(text = "Material ripped from SACD: Axis: Bold As Love"),
                commentRecord(text = "SACD extract 0.3.9.3"),
            ))
        // Over-declare formDataSize by 1024 bytes — the Castles defect shape.
        val realFormDataSize = body.size.toLong() + 4
        val dff = buildDff(body, formDataSizeOverride = realFormDataSize + 1024)

        // fileSize = actual file size; clamp triggers at real EOF before the
        // spec-declared formDataSize would walk into nothing.
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())

        assertEquals("Castles Made of Sand", meta.title)
        assertEquals("The Jimi Hendrix Experience", meta.artist)
        assertNotNull(meta.comments)
        assertEquals(2, meta.comments!!.size)
        assertEquals("Material ripped from SACD: Axis: Bold As Love", meta.comments!![0].text)
        assertEquals("SACD extract 0.3.9.3", meta.comments!![1].text)
    }

    // ── T3 — Bug 1 size-mismatch rejection ───────────────────────────────────

    @Test
    fun `T3 -- DITI count + 4 + pad != nestedSize throws truth-bearing`() {
        // Build a DITI whose count claims 100 chars but body is only 24 bytes.
        val brokenDiti = ascii("DITI") + beU64(24L) + beU32(100L) + ByteArray(20)
        val body = propChunkUncompressed() + dsdDataChunk(16) + chunk("DIIN", brokenDiti)
        val dff = buildDff(body)
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException for size-mismatched DITI")
        } catch (e: DffParseException) {
            assertTrue(
                "Message should name DITI and report sizes; got: ${e.message}",
                (e.message ?: "").contains("DITI") && (e.message ?: "").contains("count"),
            )
        }
    }

    // ── T4 — Bug 1 empty count ────────────────────────────────────────────────

    @Test
    fun `T4 -- DITI count=0 decodes to empty string (not null)`() {
        // count=0, body = 4 zero bytes.
        val emptyDiti = chunk("DITI", beU32(0L))
        val body = propChunkUncompressed() + dsdDataChunk(16) + chunk("DIIN", emptyDiti)
        val dff = buildDff(body)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals("", meta.title)
    }

    // ── T5 — Empty COMT ───────────────────────────────────────────────────────

    @Test
    fun `T5 -- COMT numComments=0 yields emptyList`() {
        val body = propChunkUncompressed() + dsdDataChunk(16) + comtChunk(comments = emptyList())
        val dff = buildDff(body)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertNotNull(meta.comments)
        assertEquals(0, meta.comments!!.size)
    }

    // ── T6 — Multi-comment COMT (parser captures all verbatim) ────────────────

    @Test
    fun `T6 -- multi-comment COMT captures every entry verbatim`() {
        val body = propChunkUncompressed() + dsdDataChunk(16) + comtChunk(listOf(
            commentRecord(year = 2024, cmtType = 1, text = "Material ripped from SACD: Album A"),
            commentRecord(year = 2024, cmtType = 1, text = "Material ripped from SACD: Album B"),
            commentRecord(year = 2024, cmtType = 0, text = "Provenance: SACD extract 0.3.9.3"),
        ))
        val dff = buildDff(body)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals(3, meta.comments?.size)
        assertEquals("Material ripped from SACD: Album A", meta.comments!![0].text)
        assertEquals("Material ripped from SACD: Album B", meta.comments!![1].text)
        assertEquals("Provenance: SACD extract 0.3.9.3", meta.comments!![2].text)
        assertEquals(2024, meta.comments!![0].timeStampYear)
        assertEquals(1, meta.comments!![0].cmtType)
        assertEquals(0, meta.comments!![2].cmtType)
    }

    // ── T7 — COMT bounds shortfall ────────────────────────────────────────────

    @Test
    fun `T7 -- COMT numComments=2 but only one fits throws`() {
        // Craft a COMT body: numComments=2 followed by one full Comment, but advertise
        // chunkSize matching only that single comment's bytes (truncates the body).
        val oneComment = commentRecord(text = "single")
        val comtBody = beU16(2) + oneComment // declares 2 but only 1 record present
        val comt = chunk("COMT", comtBody)
        val body = propChunkUncompressed() + dsdDataChunk(16) + comt
        val dff = buildDff(body)
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
            fail("Expected DffParseException for COMT bounds shortfall")
        } catch (e: DffParseException) {
            assertTrue(
                "Message should name COMT bounds shortfall; got: ${e.message}",
                (e.message ?: "").contains("COMT"),
            )
        }
    }

    // ── T8 — Odd-count DIAR with pad ──────────────────────────────────────────

    @Test
    fun `T8 -- odd-count DIAR (27 chars + pad) decodes 27 chars without pad`() {
        // "The Jimi Hendrix Experience" = 27 chars (odd).
        val artist = "The Jimi Hendrix Experience"
        val body = propChunkUncompressed() + dsdDataChunk(16) + diinChunk(title = null, artist = artist)
        val dff = buildDff(body)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals(artist, meta.artist)
        assertEquals(27, meta.artist!!.length)
    }

    // ── T9 — FRM8 over-declares (sized clamp exits cleanly) ────────────────────

    @Test
    fun `T9 -- sized clamp exits at real EOF rather than walking past`() {
        val body = propChunkUncompressed() +
            dsdDataChunk(16) +
            diinChunk(title = "Tail Title", artist = "Tail Artist")
        // Over-declare by 1024 bytes; pass the real file size as fileSize.
        val realFormDataSize = body.size.toLong() + 4
        val dff = buildDff(body, formDataSizeOverride = realFormDataSize + 1024)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals("Tail Title", meta.title)
        assertEquals("Tail Artist", meta.artist)
    }

    // ── T10 — FRM8 under-declares (clamp uses min, doesn't walk beyond spec) ──

    @Test
    fun `T10 -- under-declared FRM8 stops at spec end, ignores trailing real bytes`() {
        val realBody = propChunkUncompressed() + dsdDataChunk(16)
        val realBodySize = realBody.size.toLong()
        // Under-declare by claiming the form ends before the DIIN, then include DIIN as
        // trailing bytes beyond spec — the parser must NOT read into the DIIN.
        val trailingDiin = diinChunk(title = "Should NOT be parsed", artist = "Trailing")
        val combined = realBody + trailingDiin
        val dff = ascii("FRM8") + beU64(realBodySize + 4) + ascii("DSD ") + combined
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertNull("Title must not be parsed from beyond spec-declared end", meta.title)
        assertNull("Artist must not be parsed from beyond spec-declared end", meta.artist)
    }

    // ── T15 — Unknown-size sentinel (fileSize <= 0 trusts formDataSize) ────────

    @Test
    fun `T15 -- fileSize -1 trusts formDataSize unconditionally (unknown-size sentinel)`() {
        // Real file matches spec-declared formDataSize; pass fileSize=-1 to exercise the
        // else-branch of I3. Parser succeeds (no clamp narrowing) and returns metadata.
        val body = propChunkUncompressed() +
            dsdDataChunk(16) +
            diinChunk(title = "Unknown-Sized File", artist = "Cloud Provider")
        val dff = buildDff(body)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), -1L)
        assertEquals("Unknown-Sized File", meta.title)
        assertEquals("Cloud Provider", meta.artist)
    }

    // ── Rite of the Doubted Tongue, G2 correction (S-R3 / Conductus P1-1) — pad OUTSIDE ──

    /** Count-prefixed body with the pad byte OUTSIDE ckDataSize — the DSDIFF 1.5 §2.3 accounting. */
    private fun countPrefixedTextBodyPadOutside(text: String): ByteArray =
        beU32(iso(text).size.toLong()) + iso(text)

    /** A chunk followed by the chunk-level pad byte the §2.3 accounting puts after an odd body. */
    private fun paddedChunk(id: String, body: ByteArray): ByteArray =
        chunk(id, body) + (if (body.size % 2 != 0) ByteArray(1) else ByteArray(0))

    /**
     * TA1 (what tested): Builds a DIIN whose DIAR carries a 27-char (odd) count with
     *   ckDataSize 31 — the pad byte OUTSIDE the body, following the chunk — then a DITI, and a
     *   COMT after the DIIN; parses; asserts the artist decodes to all 27 chars (no pad), the
     *   title decodes, and the comment after the DIIN decodes (the walk resynchronised across
     *   the outside pad). A second layout puts the pad-outside DIAR LAST in an odd-sized DIIN
     *   followed by its own chunk-level pad and a COMT; asserts the same.
     * TA2 (user-observable): A DSDIFF album whose encoder places the pad byte where the spec
     *   puts it shows its real artist and title and plays, instead of being refused as a
     *   malformed container.
     * TA3 (semantics): DSDIFF 1.5 §2.3 (chunk pad outside ckDataSize) accepted alongside the
     *   pad-inside accounting T8 pins — both exist in the wild and FFmpeg accepts both; Rite of
     *   the Doubted Tongue G2 correction S-R3; Charter B2 refuses only what is structurally wrong.
     */
    @Test
    fun `pad-outside DIAR (count 27, ckDataSize 31) decodes and the walk continues to the next chunks`() {
        val artist = "The Jimi Hendrix Experience" // 27 chars (odd)
        val diinBody = paddedChunk("DIAR", countPrefixedTextBodyPadOutside(artist)) +
            chunk("DITI", countPrefixedTextBody("Castles Made of Sand"))
        val body = propChunkUncompressed() + dsdDataChunk(16) + chunk("DIIN", diinBody) +
            comtChunk(listOf(commentRecord(text = "after the DIIN")))
        val dff = buildDff(body)
        val meta = DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
        assertEquals(artist, meta.artist)
        assertEquals(27, meta.artist!!.length)
        assertEquals("Castles Made of Sand", meta.title)
        assertEquals("the walk must continue correctly past the outside pad", "after the DIIN", meta.comments!![0].text)

        // Pad-outside DIAR as the LAST nested chunk: the DIIN body itself is odd (43) and the
        // top-level odd-size rule skips the DIIN's own chunk-level pad before the COMT.
        val lastBody = propChunkUncompressed() + dsdDataChunk(16) +
            paddedChunk("DIIN", chunk("DIAR", countPrefixedTextBodyPadOutside(artist))) +
            comtChunk(listOf(commentRecord(text = "after an odd DIIN")))
        val lastDff = buildDff(lastBody)
        val lastMeta = DffContainerParser.parse(ByteArrayInputStream(lastDff), lastDff.size.toLong())
        assertEquals(artist, lastMeta.artist)
        assertEquals("after an odd DIIN", lastMeta.comments!![0].text)
    }

    /**
     * TA1 (what tested): Builds a DIAR whose count (100) exceeds what its ckDataSize (24) can
     *   hold, and a DIAR whose ckDataSize (34) declares more than count + 4 + pad (27 + 4 + 1);
     *   parses each; asserts both throw `DffParseException` with `structural == true`, naming
     *   the chunk and the count.
     * TA2 (user-observable): A DSDIFF file whose text chunk is genuinely inconsistent — the
     *   body cannot hold the text it declares, or declares bytes beyond text and pad — is
     *   refused as malformed with a plain reason rather than played with garbage tags.
     * TA3 (semantics): DSDIFF 1.5 §3.7.3/§3.7.4 structural rule as narrowed at the Doubted
     *   Tongue G2 correction (S-R3): only `nestedSize < 4 + count` or
     *   `nestedSize > 4 + count + pad` is structural; R4 (structural vs plain) of
     *   `campaign_rite_of_the_doubted_tongue.md`.
     */
    @Test
    fun `a count the body cannot hold, or a body beyond count plus pad, is still a structural refusal`() {
        val artist = "The Jimi Hendrix Experience" // 27 chars
        val cases = mapOf(
            "count exceeds body" to (ascii("DIAR") + beU64(24L) + beU32(100L) + ByteArray(20)),
            "body exceeds count + pad" to (ascii("DIAR") + beU64(34L) + beU32(27L) + iso(artist) + ByteArray(3)),
        )
        for ((label, brokenDiar) in cases) {
            val body = propChunkUncompressed() + dsdDataChunk(16) + chunk("DIIN", brokenDiar)
            val dff = buildDff(body)
            try {
                DffContainerParser.parse(ByteArrayInputStream(dff), dff.size.toLong())
                fail("$label: expected a structural DffParseException")
            } catch (e: DffParseException) {
                assertTrue("$label: must be the structural kind", e.structural)
                assertTrue(
                    "$label: message should name DIAR and the count; got: ${e.message}",
                    (e.message ?: "").contains("DIAR") && (e.message ?: "").contains("count"),
                )
            }
        }
    }

    @Test
    fun `T15b -- fileSize=-1 + over-declared FRM8 + truncated stream throws (named carve-out)`() {
        // Over-declare formDataSize by 64 bytes; do NOT add those extra bytes to the actual
        // dff bytes (stream truncates). With fileSize=-1, the clamp doesn't engage, and the
        // loop walks past real EOF — Bug 2 hazard returns for the unknown-size cohort,
        // exactly as the I3 carve-out documents.
        val body = propChunkUncompressed() + dsdDataChunk(16)
        val realFormDataSize = body.size.toLong() + 4
        val dff = ascii("FRM8") + beU64(realFormDataSize + 64) + ascii("DSD ") + body
        try {
            DffContainerParser.parse(ByteArrayInputStream(dff), -1L)
            fail("Expected DffParseException for truncated stream on unknown-size path")
        } catch (_: DffParseException) {
            // Expected — Bug 2 hazard intentionally retained for unknown-size cohort.
        }
    }
}
