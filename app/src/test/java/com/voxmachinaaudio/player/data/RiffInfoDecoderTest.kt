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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-parser tests for [RiffInfoDecoder].
 *
 * Campaign of the Honored Witnesses — G6.
 */
class RiffInfoDecoderTest {

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    /** Build a single `LIST INFO` sub-chunk: 4CC id + u32 LE size + body (null-terminated). */
    private fun sub(id: String, value: String): ByteArray {
        require(id.length == 4)
        val v = value.toByteArray(Charsets.ISO_8859_1) + 0
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(u32Le(v.size))
        out.write(v)
        if ((v.size and 1) == 1) out.write(0)  // even-pad
        return out.toByteArray()
    }

    /** Build a sub-chunk with an arbitrary raw body (caller controls termination). */
    private fun subRaw(id: String, body: ByteArray): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(u32Le(body.size))
        out.write(body)
        if ((body.size and 1) == 1) out.write(0)
        return out.toByteArray()
    }

    private fun assemble(subs: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        subs.forEach { out.write(it) }
        return out.toByteArray()
    }

    @Test
    fun valid_info_with_all_six_subchunks_populates_all_fields() {
        val body = assemble(listOf(
            sub("INAM", "My Title"),
            sub("IART", "An Artist"),
            sub("IPRD", "An Album"),
            sub("ICRD", "2024"),
            sub("IGNR", "Rock"),
            sub("ITRK", "5"),
        ))
        val tags = RiffInfoDecoder.decode(body)
        assertNotNull(tags)
        assertEquals("My Title", tags!!.title)
        assertEquals("An Artist", tags.artist)
        assertEquals("An Album", tags.album)
        assertEquals(2024, tags.year)
        assertEquals("Rock", tags.genre)
        assertEquals(5, tags.trackNumber)
    }

    @Test
    fun year_parses_from_iso_date_string() {
        val body = assemble(listOf(sub("ICRD", "2024-01-15")))
        assertEquals(2024, RiffInfoDecoder.decode(body)!!.year)
    }

    @Test
    fun year_returns_null_for_unparseable_text() {
        val body = assemble(listOf(sub("ICRD", "blah")))
        assertNull(RiffInfoDecoder.decode(body)!!.year)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U3 year-guard proof — Rite of the Single Tongue — G1/U3 (Logis P0 closure).
    // parseYear routes through asValidYear; these pin the out-of-range/in-range
    // boundary at the real parseYear call site (not the asValidYear primitive
    // in isolation). Prior to U3 this site was completely unguarded (any 4-digit
    // run admitted, e.g. "0042" -> 42).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun year_0042_out_of_plausible_range_returns_null() {
        val body = assemble(listOf(sub("ICRD", "0042")))
        assertNull(
            "U3: a 4-digit run parsing to 42 is out of the 1000..9999 plausible-year range " +
                "and must be nulled by asValidYear at the parseYear call site",
            RiffInfoDecoder.decode(body)!!.year,
        )
    }

    @Test
    fun year_99999_five_digit_run_scans_first_four_digits_in_range_survives() {
        // FOUR_DIGIT_YEAR regex scans for the FIRST 4-digit run — "99999" contains "9999"
        // starting at index 0, which is in-range (upper bound of 1000..9999).
        val body = assemble(listOf(sub("ICRD", "99999")))
        assertEquals(9999, RiffInfoDecoder.decode(body)!!.year)
    }

    @Test
    fun year_1998_in_range_survives() {
        val body = assemble(listOf(sub("ICRD", "1998")))
        assertEquals(1998, RiffInfoDecoder.decode(body)!!.year)
    }

    @Test
    fun track_parses_split_form() {
        val body = assemble(listOf(sub("ITRK", "5/10")))
        assertEquals(5, RiffInfoDecoder.decode(body)!!.trackNumber)
    }

    @Test
    fun track_returns_null_on_non_numeric() {
        val body = assemble(listOf(sub("ITRK", "blah")))
        assertNull(RiffInfoDecoder.decode(body)!!.trackNumber)
    }

    @Test
    fun text_reads_stop_at_first_null_with_extra_bytes_after_terminator() {
        // INAM body: "Title\0junkjunk" — reads stop at \0.
        val raw = "Title".toByteArray(Charsets.ISO_8859_1) + 0 + "junkjunk".toByteArray(Charsets.ISO_8859_1)
        val body = assemble(listOf(subRaw("INAM", raw)))
        assertEquals("Title", RiffInfoDecoder.decode(body)!!.title)
    }

    @Test
    fun text_reads_stop_at_chunk_size_when_no_null_terminator() {
        // INAM body: "Title" — no terminator. Reads stop at chunk size = 5.
        val raw = "Title".toByteArray(Charsets.ISO_8859_1)
        val body = assemble(listOf(subRaw("INAM", raw)))
        assertEquals("Title", RiffInfoDecoder.decode(body)!!.title)
    }

    @Test
    fun odd_size_subchunk_is_padded_to_even() {
        // 7-byte INAM "Tit\0" + 3 junk bytes, then IART after even-pad — the pad byte must be
        // skipped so IART parses correctly.
        val odd = "Tit".toByteArray(Charsets.ISO_8859_1) + 0 + "XYZ".toByteArray(Charsets.ISO_8859_1)
        require(odd.size == 7)  // sanity
        val body = assemble(listOf(
            subRaw("INAM", odd),  // 4+4+7+1pad = 16 bytes total
            sub("IART", "ArtistAfterPad"),
        ))
        val tags = RiffInfoDecoder.decode(body)!!
        assertEquals("Tit", tags.title)
        assertEquals("ArtistAfterPad", tags.artist)
    }

    @Test
    fun malformed_input_returns_null_without_throwing() {
        // Sub-chunk claims 1 GiB size — decoder must reject without throwing.
        val out = ByteArrayOutputStream()
        out.write("INAM".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(1_073_741_824))  // 1 GiB
        out.write("partial".toByteArray(Charsets.ISO_8859_1))
        assertNull(RiffInfoDecoder.decode(out.toByteArray()))
    }

    @Test
    fun empty_input_returns_null() {
        assertNull(RiffInfoDecoder.decode(ByteArray(0)))
    }

    @Test
    fun has_usable_tags_when_title_present() {
        val body = assemble(listOf(sub("INAM", "Title only")))
        val tags = RiffInfoDecoder.decode(body)!!
        assertEquals(true, tags.hasUsableTags())
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U1 real-decoder proof — Rite of the Single Tongue — G1/U1 (Logis P0 closure).
    // INAM/IART/IPRD/IGNR route through normalizeTagText. Note: RIFF INFO sub-chunk
    // text is ALREADY null-terminated by decodeNullTerminated before normalizeTagText
    // ever runs (see that function's KDoc) — so the "NUL-joined multi-value" half of
    // normalizeTagText is structurally unreachable here (the first embedded NUL is
    // already the string terminator, consumed by decodeNullTerminated). The
    // control-byte-stripping half IS reachable and is what these tests pin: a
    // sub-chunk text value carrying an embedded control byte (< 0x20, not 0x00)
    // BEFORE the terminating NUL must have that control byte stripped.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun INAM_title_with_embedded_control_byte_is_stripped_by_normalizeTagText() {
        // "Ro" + 0x01 (control byte) + "ck", then the terminating NUL.
        val raw = byteArrayOf('R'.code.toByte(), 'o'.code.toByte(), 0x01, 'c'.code.toByte(), 'k'.code.toByte(), 0)
        val body = assemble(listOf(subRaw("INAM", raw)))
        assertEquals(
            "U1: embedded control byte (0x01) in INAM text must be stripped by normalizeTagText",
            "Rock",
            RiffInfoDecoder.decode(body)!!.title,
        )
    }

    @Test
    fun IART_artist_with_embedded_control_byte_is_stripped_by_normalizeTagText() {
        val raw = "Pink".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x1F) +
            "Floyd".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0)
        val body = assemble(listOf(subRaw("IART", raw)))
        assertEquals("PinkFloyd", RiffInfoDecoder.decode(body)!!.artist)
    }

    @Test
    fun IPRD_album_with_embedded_control_byte_is_stripped_by_normalizeTagText() {
        val raw = "The".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x02) +
            "Wall".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0)
        val body = assemble(listOf(subRaw("IPRD", raw)))
        assertEquals("TheWall", RiffInfoDecoder.decode(body)!!.album)
    }

    @Test
    fun IGNR_genre_with_embedded_control_byte_is_stripped_by_normalizeTagText() {
        val raw = "Ro".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x03) +
            "ck".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0)
        val body = assemble(listOf(subRaw("IGNR", raw)))
        assertEquals("Rock", RiffInfoDecoder.decode(body)!!.genre)
    }

    @Test
    fun INAM_all_control_bytes_collapses_to_null() {
        // Only control bytes (no printable content) before the terminator — strips to
        // empty, which normalizeTagText's blank-fold then collapses to null.
        val raw = byteArrayOf(0x01, 0x02, 0x03, 0)
        val body = assemble(listOf(subRaw("INAM", raw)))
        assertNull(RiffInfoDecoder.decode(body)!!.title)
    }

    /**
     * Negative control (load-bearing — proves [INAM_all_control_bytes_collapses_to_null]
     * is not vacuous): without normalizeTagText, the raw ISO-8859-1 decode of the
     * control bytes `[0x01,0x02,0x03]` is a 3-character NON-EMPTY string (unprintable
     * characters are not "empty" to `String.isNotEmpty()`), so [RiffInfoTags.title]
     * would surface as that 3-char string, NOT null, if normalizeTagText's blank-fold
     * were removed. This confirms the sibling test's null result is attributable to
     * normalization, not to an accidentally-empty raw payload.
     */
    @Test
    fun INAM_all_control_bytes_raw_payload_is_non_empty_proving_null_comes_from_normalization() {
        val raw = byteArrayOf(0x01, 0x02, 0x03, 0)
        val rawDecodedLength = String(raw, 0, 3, Charsets.ISO_8859_1).length
        assertEquals(
            "sanity: the raw (pre-terminator) payload must be non-empty so the sibling " +
                "test's null result is attributable to normalizeTagText, not an empty input",
            3,
            rawDecodedLength,
        )
        val body = assemble(listOf(subRaw("INAM", raw)))
        assertNull(RiffInfoDecoder.decode(body)!!.title)
    }
}
