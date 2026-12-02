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

/**
 * Unit tests for [Id3v1FooterDecoder].
 *
 * All fixtures are built programmatically — no binary files committed. The footer is
 * a fixed 128-byte block; the [tag] builder below populates fields by offset.
 *
 * Campaign of the Honored Witnesses — G5.
 */
class Id3v1FooterDecoderTest {

    private fun blankFooter(): ByteArray = ByteArray(128).also {
        it[0] = 'T'.code.toByte()
        it[1] = 'A'.code.toByte()
        it[2] = 'G'.code.toByte()
    }

    /**
     * Encode [text] into [bytes] at [offset] using ISO-8859-1, padding the [length]-byte
     * slot with [pad] (default 0x00).
     */
    private fun setText(bytes: ByteArray, offset: Int, length: Int, text: String, pad: Byte = 0) {
        val enc = text.toByteArray(Charsets.ISO_8859_1)
        for (i in 0 until length) {
            bytes[offset + i] = if (i < enc.size) enc[i] else pad
        }
    }

    @Test
    fun decodes_well_formed_v1_0_footer() {
        val tag = blankFooter()
        setText(tag, 3, 30, "Imagine")
        setText(tag, 33, 30, "John Lennon")
        setText(tag, 63, 30, "Imagine")
        setText(tag, 93, 4, "1971")
        setText(tag, 97, 30, "comment text")
        tag[127] = 17  // "Rock"
        val out = Id3v1FooterDecoder.decode(tag)
        assertNotNull(out)
        assertEquals("Imagine", out!!.title)
        assertEquals("John Lennon", out.artist)
        assertEquals("Imagine", out.album)
        assertEquals(1971, out.year)
        assertEquals("comment text", out.comment)
        assertEquals("Rock", out.genre)
        assertNull("v1.0: no track number", out.trackNumber)
    }

    @Test
    fun detects_v1_1_track_number_in_trailing_comment_byte() {
        val tag = blankFooter()
        setText(tag, 3, 30, "Track Title")
        setText(tag, 33, 30, "Artist")
        setText(tag, 63, 30, "Album")
        setText(tag, 93, 4, "1985")
        // v1.1: 28-byte comment, byte 28 == 0x00, byte 29 == track number
        setText(tag, 97, 28, "short comment")
        tag[97 + 28] = 0x00
        tag[97 + 29] = 7
        tag[127] = 13  // "Pop"
        val out = Id3v1FooterDecoder.decode(tag)
        assertNotNull(out)
        assertEquals(7, out!!.trackNumber)
        assertEquals("short comment", out.comment)
        assertEquals("Pop", out.genre)
    }

    @Test
    fun space_padded_title_decodes_same_as_zero_padded() {
        val zeroPadded = blankFooter().also { setText(it, 3, 30, "Hello", pad = 0) }
        val spacePadded = blankFooter().also { setText(it, 3, 30, "Hello", pad = 0x20) }
        assertEquals(
            Id3v1FooterDecoder.decode(zeroPadded)!!.title,
            Id3v1FooterDecoder.decode(spacePadded)!!.title,
        )
        assertEquals("Hello", Id3v1FooterDecoder.decode(spacePadded)!!.title)
    }

    @Test
    fun latin1_byte_0xE9_decodes_as_e_acute_not_jvm_default() {
        // Title: "Café" — final char is U+00E9 (é). ISO-8859-1 encoding of é is 0xE9.
        // If the decoder fell back to JVM default charset (UTF-8 on most JVMs) the
        // stray 0xE9 byte would surface as the replacement char U+FFFD, NOT é.
        val tag = blankFooter()
        // Hand-build title bytes: "Caf" + 0xE9 + pad.
        tag[3] = 'C'.code.toByte()
        tag[4] = 'a'.code.toByte()
        tag[5] = 'f'.code.toByte()
        tag[6] = 0xE9.toByte()
        // remainder zero
        val out = Id3v1FooterDecoder.decode(tag)
        assertNotNull(out)
        assertEquals("Café", out!!.title)
        assertEquals('é', out.title!!.last())
    }

    @Test
    fun genre_index_in_range_resolves() {
        val tag = blankFooter().apply { this[127] = 0 }  // "Blues"
        assertEquals("Blues", Id3v1FooterDecoder.decode(tag)!!.genre)
    }

    @Test
    fun genre_index_winamp_extension_range_resolves() {
        val tag = blankFooter().apply { this[127] = 80.toByte() }  // "Folk"
        assertEquals("Folk", Id3v1FooterDecoder.decode(tag)!!.genre)
    }

    @Test
    fun genre_index_out_of_range_returns_null_genre() {
        val tag = blankFooter().apply { this[127] = 255.toByte() }  // 255 > 191
        val out = Id3v1FooterDecoder.decode(tag)
        assertNotNull(out)
        assertNull(out!!.genre)
    }

    @Test
    fun file_smaller_than_128_bytes_returns_null() {
        assertNull(Id3v1FooterDecoder.decode(ByteArray(127)))
        assertNull(Id3v1FooterDecoder.decode(ByteArray(0)))
    }

    @Test
    fun file_larger_than_128_bytes_returns_null() {
        // Decoder contract: caller pre-slices to exactly 128 bytes. Anything else null.
        val tag = ByteArray(129)
        tag[0] = 'T'.code.toByte()
        tag[1] = 'A'.code.toByte()
        tag[2] = 'G'.code.toByte()
        assertNull(Id3v1FooterDecoder.decode(tag))
    }

    @Test
    fun missing_TAG_magic_returns_null() {
        val noMagic = ByteArray(128)
        assertNull(Id3v1FooterDecoder.decode(noMagic))
        val wrongMagic = ByteArray(128).also {
            it[0] = 'X'.code.toByte()
            it[1] = 'A'.code.toByte()
            it[2] = 'G'.code.toByte()
        }
        assertNull(Id3v1FooterDecoder.decode(wrongMagic))
    }

    @Test
    fun empty_after_trim_fields_surface_as_null() {
        val tag = blankFooter()
        // All-zero title slot → empty after trim → null
        setText(tag, 3, 30, "Some Title")
        // Leave artist/album/year/comment all-zero
        val out = Id3v1FooterDecoder.decode(tag)
        assertNotNull(out)
        assertNull(out!!.artist)
        assertNull(out.album)
        assertNull(out.year)
        assertNull(out.comment)
        assertEquals("Some Title", out.title)
    }

    @Test
    fun space_only_field_surfaces_as_null() {
        val tag = blankFooter()
        // 30 spaces (no real content)
        for (i in 33 until 63) tag[i] = 0x20.toByte()
        val out = Id3v1FooterDecoder.decode(tag)
        assertNotNull(out)
        assertNull("All-space artist field → null", out!!.artist)
    }

    @Test
    fun year_non_numeric_returns_null_year() {
        val tag = blankFooter()
        setText(tag, 93, 4, "abcd")
        assertNull(Id3v1FooterDecoder.decode(tag)!!.year)
    }

    @Test
    fun year_partial_numeric_pad_zero_returns_null() {
        val tag = blankFooter()
        // "19" + 0x00 0x00 → trimmed to "19" → 19, not in 1000..9999 → null
        tag[93] = '1'.code.toByte()
        tag[94] = '9'.code.toByte()
        assertNull(Id3v1FooterDecoder.decode(tag)!!.year)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U3 year-guard proof — Rite of the Single Tongue — G1/U3 (Logis P0 closure).
    // decodeYear routes through asValidYear; these pin the out-of-range/in-range
    // boundary at the real decodeYear call site (not the asValidYear primitive
    // in isolation).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun year_0042_four_digit_field_out_of_plausible_range_returns_null() {
        val tag = blankFooter()
        setText(tag, 93, 4, "0042")
        assertNull(
            "U3: a 4-digit field parsing to 42 is out of the 1000..9999 plausible-year " +
                "range and must be nulled by asValidYear at the decodeYear call site",
            Id3v1FooterDecoder.decode(tag)!!.year,
        )
    }

    @Test
    fun year_0000_returns_null() {
        val tag = blankFooter()
        setText(tag, 93, 4, "0000")
        assertNull(Id3v1FooterDecoder.decode(tag)!!.year)
    }

    @Test
    fun year_1998_in_range_survives() {
        val tag = blankFooter()
        setText(tag, 93, 4, "1998")
        assertEquals(1998, Id3v1FooterDecoder.decode(tag)!!.year)
    }

    @Test
    fun hasUsableTags_predicate_matches_id3v2_shape() {
        val tag = blankFooter()
        setText(tag, 3, 30, "Title Only")
        val out = Id3v1FooterDecoder.decode(tag)!!
        assertEquals(true, out.hasUsableTags())

        val empty = blankFooter()
        val emptyOut = Id3v1FooterDecoder.decode(empty)!!
        assertEquals(false, emptyOut.hasUsableTags())
    }

    @Test
    fun trailing_track_byte_zero_is_NOT_v1_1() {
        // comment[28] == 0x00 AND comment[29] == 0x00 → NOT v1.1; trackNumber stays null.
        val tag = blankFooter()
        setText(tag, 3, 30, "T")
        setText(tag, 97, 30, "comment")
        // Both byte 125 and byte 126 are already 0 from the blank pad.
        val out = Id3v1FooterDecoder.decode(tag)!!
        assertNull(out.trackNumber)
    }

    @Test
    fun v1_1_with_long_comment_truncates_at_28_bytes() {
        val tag = blankFooter()
        setText(tag, 3, 30, "T")
        // Write 28 chars + 0x00 + track byte
        for (i in 0 until 28) tag[97 + i] = ('a' + (i % 26)).code.toByte()
        tag[97 + 28] = 0x00
        tag[97 + 29] = 3
        val out = Id3v1FooterDecoder.decode(tag)!!
        assertEquals(3, out.trackNumber)
        assertEquals(28, out.comment!!.length)
    }
}
