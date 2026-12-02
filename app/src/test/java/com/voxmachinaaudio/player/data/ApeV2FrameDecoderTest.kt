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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-JVM unit tests for [ApeV2FrameDecoder]. Hand-synthesized byte vectors — no licensed
 * audio fixtures. Mirrors the [com.voxmachinaaudio.player.audio.wavpack.WavpackHeaderProbeTest]
 * synthesis-helper discipline.
 *
 * Campaign of the Honored Witnesses — G3.
 *
 * Errant P2-a closure (Rite of the Whole Tag post-audit): legacy bulk `decode`
 * entry was annotated `@Deprecated(WARNING)` by the rite for production callers;
 * this test class is one of the deliberately-retained test-fixture call sites.
 * Class-level suppression keeps the deprecation signal focused at production
 * call sites where it matters.
 */
@Suppress("DEPRECATION")
class ApeV2FrameDecoderTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Synthesis helpers
    // ─────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    /** Build an APEv2 item: [valueSize u32][flags u32][key bytes][0x00][value bytes]. */
    private fun item(key: String, value: ByteArray, type: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(u32Le(value.size))
        out.write(u32Le(type))
        out.write(key.toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(value)
        return out.toByteArray()
    }

    private fun textItem(key: String, value: String): ByteArray =
        item(key, value.toByteArray(Charsets.UTF_8), type = 0x0)

    private fun binaryItem(key: String, value: ByteArray): ByteArray =
        item(key, value, type = 0x2)

    /**
     * Build a complete APEv2 footer block (items + 32-byte footer). Returns the bytes
     * that, written at end-of-file, constitute a valid APEv2 tag.
     */
    private fun apeFooterBlock(items: List<ByteArray>): ByteArray {
        val itemsBytes = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        val tagSize = itemsBytes.size + 32  // items + footer
        val out = ByteArrayOutputStream()
        out.write(itemsBytes)
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))      // version
        out.write(u32Le(tagSize))
        out.write(u32Le(items.size))
        out.write(u32Le(0))         // flags
        out.write(ByteArray(8))     // reserved
        return out.toByteArray()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun decode_minimal_tag_returns_text_fields() {
        val tail = apeFooterBlock(listOf(
            textItem("Title", "How Will I Know"),
            textItem("Artist", "Whitney Houston"),
            textItem("Album", "Whitney Houston"),
            textItem("Year", "1985"),
            textItem("Track", "5"),
        ))
        val tags = ApeV2FrameDecoder.decode(tail)
        assertNotNull(tags)
        tags!!
        assertEquals("How Will I Know", tags.title)
        assertEquals("Whitney Houston", tags.artist)
        assertEquals("Whitney Houston", tags.album)
        assertEquals(1985, tags.year)
        assertEquals(5, tags.trackNumber)
        assertNull(tags.picture)
    }

    @Test
    fun decode_track_with_slash_takes_leading_int() {
        val tail = apeFooterBlock(listOf(textItem("Track", "3/12")))
        val tags = ApeV2FrameDecoder.decode(tail)
        assertEquals(3, tags!!.trackNumber)
    }

    @Test
    fun decode_track_non_numeric_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("Track", "side-A")))
        val tags = ApeV2FrameDecoder.decode(tail)
        assertNull(tags!!.trackNumber)
    }

    @Test
    fun decode_disc_with_slash_takes_leading_int() {
        val tail = apeFooterBlock(listOf(textItem("Disc", "2/3")))
        val tags = ApeV2FrameDecoder.decode(tail)
        assertEquals(2, tags!!.discNumber)
    }

    @Test
    fun decode_album_artist_casefold_variants_all_yield_canonical_field() {
        for (key in listOf("Album Artist", "AlbumArtist", "Album artist", "album artist", "ALBUMARTIST")) {
            val tail = apeFooterBlock(listOf(textItem(key, "Various Artists")))
            val tags = ApeV2FrameDecoder.decode(tail)
            assertEquals("key=$key", "Various Artists", tags!!.albumArtist)
        }
    }

    @Test
    fun decode_cuesheet_item_decoded_as_utf8_string() {
        val cueText = "FILE \"track.wav\" WAVE\n  TRACK 01 AUDIO\n    INDEX 01 00:00:00\n"
        val tail = apeFooterBlock(listOf(textItem("Cuesheet", cueText)))
        val tags = ApeV2FrameDecoder.decode(tail)
        assertEquals(cueText, tags!!.cueSheetRaw)
    }

    @Test
    fun decode_cover_art_front_points_at_raw_image_bytes() {
        // Description "cover.jpg" + null + minimal JPEG header bytes.
        val description = "cover.jpg".toByteArray(Charsets.UTF_8)
        val jpegMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val value = ByteArrayOutputStream().apply {
            write(description); write(0); write(jpegMagic)
        }.toByteArray()
        val tail = apeFooterBlock(listOf(binaryItem("Cover Art (Front)", value)))
        val tags = ApeV2FrameDecoder.decode(tail, tailFileOffset = 1000L)
        val pic = tags!!.picture
        assertNotNull(pic)
        pic!!
        assertEquals("image/jpeg", pic.mime)
        assertEquals("cover.jpg", pic.description)
        assertEquals(jpegMagic.size, pic.size)
        // Round-trip: read pic.size bytes from (pic.offsetWithinChunk - tailFileOffset)
        val localOffset = (pic.offsetWithinChunk - 1000L).toInt()
        assertEquals(0xFF.toByte(), tail[localOffset])
        assertEquals(0xD8.toByte(), tail[localOffset + 1])
    }

    @Test
    fun decode_id3v1_footer_prefixed_apev2_still_resolves() {
        val ape = apeFooterBlock(listOf(textItem("Title", "Cinema Show")))
        // Append 128-byte ID3v1 footer AFTER APEv2 (real-world layout: ID3v1 at end).
        // But the spec/convention requires the APEv2 to come BEFORE the ID3v1 footer.
        val id3v1 = ByteArray(128).also {
            it[0] = 'T'.code.toByte(); it[1] = 'A'.code.toByte(); it[2] = 'G'.code.toByte()
        }
        val tail = ape + id3v1
        val tags = ApeV2FrameDecoder.decode(tail)
        assertNotNull("Decoder must skip ID3v1 footer before APEv2 search", tags)
        assertEquals("Cinema Show", tags!!.title)
    }

    @Test
    fun decode_missing_preamble_returns_null() {
        // 64 bytes of junk — no "APETAGEX".
        val junk = ByteArray(64) { (it and 0x7F).toByte() }
        assertNull(ApeV2FrameDecoder.decode(junk))
    }

    @Test
    fun decode_tag_size_overflow_returns_null() {
        // Craft a footer with tagSize = 2 MiB (above 1 MiB cap).
        val out = ByteArrayOutputStream()
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(2 * 1024 * 1024))  // tagSize > MAX_TAG_SIZE
        out.write(u32Le(1))
        out.write(u32Le(0))
        out.write(ByteArray(8))
        assertNull(ApeV2FrameDecoder.decode(out.toByteArray()))
    }

    @Test
    fun decode_item_count_overflow_returns_null() {
        // Craft a minimal but item-count-overflowing footer.
        val out = ByteArrayOutputStream()
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(32))         // tagSize == footer only
        out.write(u32Le(10_000))     // itemCount > MAX_ITEM_COUNT
        out.write(u32Le(0))
        out.write(ByteArray(8))
        assertNull(ApeV2FrameDecoder.decode(out.toByteArray()))
    }

    @Test
    fun decode_truncated_buffer_returns_null() {
        // Less than 32 bytes — cannot host a footer.
        assertNull(ApeV2FrameDecoder.decode(ByteArray(10)))
        assertNull(ApeV2FrameDecoder.decode(ByteArray(0)))
    }

    @Test
    fun decode_year_extracts_4_digit_run_from_iso_date() {
        val tail = apeFooterBlock(listOf(textItem("Year", "1985-03-12")))
        assertEquals(1985, ApeV2FrameDecoder.decode(tail)!!.year)
    }

    @Test
    fun decode_year_returns_null_when_no_4_digit_run() {
        val tail = apeFooterBlock(listOf(textItem("Year", "MCMLXXXV")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.year)
    }

    @Test
    fun decode_apev2_with_leading_padding_zeros_still_resolves() {
        // Trailing junk before the footer (e.g., gap between audio body and tag).
        val ape = apeFooterBlock(listOf(textItem("Title", "Padding Test")))
        val tail = ByteArray(256) + ape
        val tags = ApeV2FrameDecoder.decode(tail)
        assertNotNull(tags)
        assertEquals("Padding Test", tags!!.title)
    }

    @Test
    fun decode_genre_text_surfaces() {
        val tail = apeFooterBlock(listOf(textItem("Genre", "Soul")))
        assertEquals("Soul", ApeV2FrameDecoder.decode(tail)!!.genre)
    }

    @Test
    fun decode_apev2_zero_item_count_returns_null() {
        // Defensive: items must be > 0 to admit (0 is structurally meaningless).
        val out = ByteArrayOutputStream()
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(32))
        out.write(u32Le(0))
        out.write(u32Le(0))
        out.write(ByteArray(8))
        assertNull(ApeV2FrameDecoder.decode(out.toByteArray()))
    }

    @Test
    fun decode_tail_file_offset_threads_through_to_picture() {
        // tailFileOffset is added into picture.offsetWithinChunk. This is the seam
        // WavpackExtractor relies on so APIC consumers receive absolute file offset.
        val description = "front.png".toByteArray(Charsets.UTF_8)
        val pngMagic = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
            0x0D, 0x0A, 0x1A, 0x0A)
        val value = ByteArrayOutputStream().apply {
            write(description); write(0); write(pngMagic)
        }.toByteArray()
        val tail = apeFooterBlock(listOf(binaryItem("Cover Art (Front)", value)))
        val tags = ApeV2FrameDecoder.decode(tail, tailFileOffset = 42_000L)
        val pic = tags!!.picture!!
        assertTrue("offsetWithinChunk must be ≥ tailFileOffset", pic.offsetWithinChunk >= 42_000L)
        assertEquals("image/png", pic.mime)
    }

    // =========================================================================
    // albumartist C-I8 sentinel-guard tests — Rite of the Album's Banner
    // =========================================================================

    @Test
    fun decode_albumartist_key_surfaces_value() {
        val tail = apeFooterBlock(listOf(textItem("Album Artist", "Pink Floyd")))
        assertEquals("Pink Floyd", ApeV2FrameDecoder.decode(tail)!!.albumArtist)
    }

    @Test
    fun decode_albumartist_canonical_key_surfaces_value() {
        val tail = apeFooterBlock(listOf(textItem("AlbumArtist", "Pink Floyd")))
        assertEquals("Pink Floyd", ApeV2FrameDecoder.decode(tail)!!.albumArtist)
    }

    @Test
    fun decode_albumartist_absent_is_null() {
        val tail = apeFooterBlock(listOf(textItem("Title", "Song Only")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.albumArtist)
    }

    @Test
    fun C_I8_APE_albumartist_sentinel_unknown_angle_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("Album Artist", "<unknown>")))
        assertNull(
            "C-I8: <unknown> must not propagate as albumArtist via APE",
            ApeV2FrameDecoder.decode(tail)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_APE_albumartist_sentinel_Unknown_Artist_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("Album Artist", "Unknown Artist")))
        assertNull(
            "C-I8: Unknown Artist must not propagate as albumArtist via APE",
            ApeV2FrameDecoder.decode(tail)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_APE_albumartist_sentinel_none_angle_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("Album Artist", "<none>")))
        assertNull(
            "C-I8: <none> must not propagate as albumArtist via APE",
            ApeV2FrameDecoder.decode(tail)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_APE_albumartist_sentinel_uppercase_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("Album Artist", "UNKNOWN ARTIST")))
        assertNull(
            "C-I8: UNKNOWN ARTIST (uppercase) must not propagate via APE",
            ApeV2FrameDecoder.decode(tail)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_APE_albumartist_sentinel_whitespace_padded_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("Album Artist", "  unknown  ")))
        assertNull(
            "C-I8: '  unknown  ' (padded) must not propagate as albumArtist via APE",
            ApeV2FrameDecoder.decode(tail)!!.albumArtist,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Wider Witness — composer / compilation / bpm / initialKey
    // positive + sentinel + alias + domain assertions on the bulk decode path.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun WW_composer_positive() {
        val tail = apeFooterBlock(listOf(textItem("composer", "J. S. Bach")))
        assertEquals("J. S. Bach", ApeV2FrameDecoder.decode(tail)!!.composer)
    }

    @Test
    fun WW_compilation_one_is_true() {
        val tail = apeFooterBlock(listOf(textItem("compilation", "1")))
        assertEquals(true, ApeV2FrameDecoder.decode(tail)!!.compilation)
    }

    @Test
    fun WW_compilation_other_is_null() {
        val tail = apeFooterBlock(listOf(textItem("compilation", "yes")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.compilation)
    }

    @Test
    fun WW_bpm_in_range_positive() {
        val tail = apeFooterBlock(listOf(textItem("bpm", "128")))
        assertEquals(128, ApeV2FrameDecoder.decode(tail)!!.bpm)
    }

    @Test
    fun WW_bpm_out_of_domain_null() {
        val tail = apeFooterBlock(listOf(textItem("bpm", "5000")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.bpm)
    }

    @Test
    fun WW_initialkey_positive() {
        val tail = apeFooterBlock(listOf(textItem("initialkey", "Am")))
        assertEquals("Am", ApeV2FrameDecoder.decode(tail)!!.initialKey)
    }

    @Test
    fun WW_key_alias_positive() {
        val tail = apeFooterBlock(listOf(textItem("key", "Cmaj")))
        assertEquals("Cmaj", ApeV2FrameDecoder.decode(tail)!!.initialKey)
    }

    @Test
    fun WW_genre_watermark_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("genre", "heydj.pro")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.genre)
    }

    @Test
    fun WW_genre_positive() {
        val tail = apeFooterBlock(listOf(textItem("genre", "Electronic")))
        assertEquals("Electronic", ApeV2FrameDecoder.decode(tail)!!.genre)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1 (bulk-decoder path). Discriminator
    // cascade: flat keys, NO space-fold branches.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SP_all_four_discriminators_null_when_absent() {
        val tail = apeFooterBlock(listOf(textItem("Title", "X")))
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertNull(tags.albumMbid)
        assertNull(tags.albumMedia)
        assertNull(tags.albumVersion)
        assertNull(tags.albumCatalogNumber)
    }

    @Test
    fun SP_musicbrainz_albumid_positive() {
        val tail = apeFooterBlock(listOf(textItem("musicbrainz_albumid", "abc-123")))
        assertEquals("abc-123", ApeV2FrameDecoder.decode(tail)!!.albumMbid)
    }

    @Test
    fun SP_media_positive() {
        val tail = apeFooterBlock(listOf(textItem("media", "Vinyl")))
        assertEquals("Vinyl", ApeV2FrameDecoder.decode(tail)!!.albumMedia)
    }

    @Test
    fun SP_version_positive() {
        val tail = apeFooterBlock(listOf(textItem("version", "Deluxe Edition")))
        assertEquals("Deluxe Edition", ApeV2FrameDecoder.decode(tail)!!.albumVersion)
    }

    @Test
    fun SP_subtitle_alias_for_version() {
        val tail = apeFooterBlock(listOf(textItem("subtitle", "Remastered")))
        assertEquals("Remastered", ApeV2FrameDecoder.decode(tail)!!.albumVersion)
    }

    @Test
    fun SP_catalognumber_positive() {
        val tail = apeFooterBlock(listOf(textItem("catalognumber", "CAT-001")))
        assertEquals("CAT-001", ApeV2FrameDecoder.decode(tail)!!.albumCatalogNumber)
    }

    @Test
    fun SP_key_case_insensitive_via_canonicalKey() {
        // APEv2 canonicalKey() lowercases all keys before matching.
        val tail = apeFooterBlock(listOf(textItem("MusicBrainz_AlbumId", "mixed-case")))
        assertEquals("mixed-case", ApeV2FrameDecoder.decode(tail)!!.albumMbid)
    }

    @Test
    fun SP_blank_value_collapses_to_null() {
        val tail = apeFooterBlock(listOf(textItem("catalognumber", "")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.albumCatalogNumber)
    }

    @Test
    fun SP_no_space_fold_for_media_space_variant() {
        // Unlike albumartist, these four keys have NO space-fold convention.
        val tail = apeFooterBlock(listOf(textItem("album media", "should-not-match")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.albumMedia)
    }

    @Test
    fun SP_all_four_present_simultaneously() {
        val tail = apeFooterBlock(
            listOf(
                textItem("musicbrainz_albumid", "mb-id-1"),
                textItem("media", "CD"),
                textItem("version", "Anniversary Edition"),
                textItem("catalognumber", "CAT-002"),
            )
        )
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertEquals("mb-id-1", tags.albumMbid)
        assertEquals("CD", tags.albumMedia)
        assertEquals("Anniversary Edition", tags.albumVersion)
        assertEquals("CAT-002", tags.albumCatalogNumber)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Marked Pressing — Gate 1 (bulk-decoder path). barcode (flat key,
    // no space-fold) + label/publisher (alias, first-wins).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun MP_both_null_when_absent() {
        val tail = apeFooterBlock(listOf(textItem("Title", "X")))
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertNull(tags.albumBarcode)
        assertNull(tags.recordLabel)
    }

    @Test
    fun MP_barcode_positive() {
        val tail = apeFooterBlock(listOf(textItem("barcode", "0888072364893")))
        assertEquals("0888072364893", ApeV2FrameDecoder.decode(tail)!!.albumBarcode)
    }

    @Test
    fun MP_barcode_blank_value_collapses_to_null() {
        val tail = apeFooterBlock(listOf(textItem("barcode", "")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.albumBarcode)
    }

    @Test
    fun MP_barcode_key_case_insensitive_via_canonicalKey() {
        val tail = apeFooterBlock(listOf(textItem("Barcode", "mixed-case")))
        assertEquals("mixed-case", ApeV2FrameDecoder.decode(tail)!!.albumBarcode)
    }

    @Test
    fun MP_label_positive() {
        val tail = apeFooterBlock(listOf(textItem("label", "Sub Pop")))
        assertEquals("Sub Pop", ApeV2FrameDecoder.decode(tail)!!.recordLabel)
    }

    @Test
    fun MP_publisher_alias_for_label() {
        val tail = apeFooterBlock(listOf(textItem("publisher", "Matador Records")))
        assertEquals("Matador Records", ApeV2FrameDecoder.decode(tail)!!.recordLabel)
    }

    @Test
    fun MP_label_first_wins_over_publisher_when_label_encountered_first() {
        val tail = apeFooterBlock(
            listOf(textItem("label", "Sub Pop"), textItem("publisher", "Matador Records"))
        )
        assertEquals("Sub Pop", ApeV2FrameDecoder.decode(tail)!!.recordLabel)
    }

    @Test
    fun MP_publisher_wins_when_encountered_before_label() {
        val tail = apeFooterBlock(
            listOf(textItem("publisher", "Matador Records"), textItem("label", "Sub Pop"))
        )
        assertEquals("Matador Records", ApeV2FrameDecoder.decode(tail)!!.recordLabel)
    }

    @Test
    fun MP_no_space_fold_for_bar_code_space_variant() {
        val tail = apeFooterBlock(listOf(textItem("bar code", "should-not-match")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.albumBarcode)
    }

    @Test
    fun MP_both_present_simultaneously_alongside_sundered_pressing_fields() {
        val tail = apeFooterBlock(
            listOf(
                textItem("musicbrainz_albumid", "mb-id-1"),
                textItem("barcode", "0888072364893"),
                textItem("label", "Sub Pop"),
                textItem("media", "CD"),
            )
        )
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertEquals("mb-id-1", tags.albumMbid)
        assertEquals("0888072364893", tags.albumBarcode)
        assertEquals("Sub Pop", tags.recordLabel)
        assertEquals("CD", tags.albumMedia)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier α, Gate 2 (bulk-decoder
    // path). isrc (flat key, no space-fold variant — same discipline as barcode).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_isrc_null_when_absent() {
        val tail = apeFooterBlock(listOf(textItem("Title", "X")))
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertNull(tags.isrc)
    }

    @Test
    fun AW_isrc_positive() {
        val tail = apeFooterBlock(listOf(textItem("isrc", "USRC17607839")))
        assertEquals("USRC17607839", ApeV2FrameDecoder.decode(tail)!!.isrc)
    }

    @Test
    fun AW_isrc_key_case_insensitive_via_canonicalKey() {
        val tail = apeFooterBlock(listOf(textItem("ISRC", "mixed-case")))
        assertEquals("mixed-case", ApeV2FrameDecoder.decode(tail)!!.isrc)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier β, Gate 3 (bulk-decoder
    // path). Six new fields: "original date" (distinct from "year"/"date"),
    // style, "release country", producer, engineer, mixer — all flat keys.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_tier_beta_null_when_absent() {
        val tail = apeFooterBlock(listOf(textItem("Title", "X")))
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertNull(tags.releaseDate)
        assertNull(tags.style)
        assertNull(tags.country)
        assertNull(tags.producer)
        assertNull(tags.engineer)
        assertNull(tags.mixer)
    }

    @Test
    fun `AW_original_date_positive`() {
        val tail = apeFooterBlock(listOf(textItem("original date", "1987-07-15")))
        assertEquals("1987-07-15", ApeV2FrameDecoder.decode(tail)!!.releaseDate)
    }

    @Test
    fun `AW_original_date_type_widening -- original date populates releaseDate NOT year, year populates year NOT releaseDate`() {
        val originalDateTail = apeFooterBlock(listOf(textItem("original date", "1987-07-15")))
        val originalDateTags = ApeV2FrameDecoder.decode(originalDateTail)!!
        assertEquals("1987-07-15", originalDateTags.releaseDate)
        assertNull("'original date' must NOT populate the recording-year arm", originalDateTags.year)

        val yearTail = apeFooterBlock(listOf(textItem("year", "1985")))
        val yearTags = ApeV2FrameDecoder.decode(yearTail)!!
        assertEquals(1985, yearTags.year)
        assertNull("'year' must NOT populate the original-release-date arm", yearTags.releaseDate)
    }

    @Test
    fun AW_style_positive() {
        val tail = apeFooterBlock(listOf(textItem("style", "IDM")))
        assertEquals("IDM", ApeV2FrameDecoder.decode(tail)!!.style)
    }

    @Test
    fun `AW_release_country_positive`() {
        val tail = apeFooterBlock(listOf(textItem("release country", "UK")))
        assertEquals("UK", ApeV2FrameDecoder.decode(tail)!!.country)
    }

    @Test
    fun AW_producer_positive_not_TIPL_style() {
        val tail = apeFooterBlock(listOf(textItem("producer", "Boards Of Canada")))
        assertEquals("Boards Of Canada", ApeV2FrameDecoder.decode(tail)!!.producer)
    }

    @Test
    fun AW_engineer_positive() {
        val tail = apeFooterBlock(listOf(textItem("engineer", "Some Engineer")))
        assertEquals("Some Engineer", ApeV2FrameDecoder.decode(tail)!!.engineer)
    }

    @Test
    fun AW_mixer_positive() {
        val tail = apeFooterBlock(listOf(textItem("mixer", "Some Mixer")))
        assertEquals("Some Mixer", ApeV2FrameDecoder.decode(tail)!!.mixer)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U1 real-decoder proof (bulk decodeInternal path) — Rite of the Single Tongue
    // — G1/U1 (Logis P0 closure). APEv2 UTF8/LOCATOR items route through
    // normalizeTagText; `cuesheet` is exempt. APEv2 text-item values are
    // length-prefixed (u32 valueSize), NOT null-terminated, so an embedded NUL
    // genuinely survives into the string normalizeTagText receives.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun U1_bulk_Title_NUL_joined_multi_value_collapses_to_first_segment() {
        val value = "Rock" + '\u0000' + "Rock (Remastered)"
        val tail = apeFooterBlock(listOf(textItem("Title", value)))
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertEquals(
            "U1 bulk path: NUL-joined multi-value Title must collapse to first non-blank segment",
            "Rock",
            tags.title,
        )
    }

    @Test
    fun U1_bulk_Artist_embedded_control_byte_is_stripped() {
        val value = "Ro" + '\u0001' + "ck"
        val tail = apeFooterBlock(listOf(textItem("Artist", value)))
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertEquals(
            "U1 bulk path: embedded control byte (0x01) in Artist must be stripped by normalizeTagText",
            "Rock",
            tags.artist,
        )
    }

    @Test
    fun U1_bulk_cuesheet_is_exempt_NUL_join_survives_verbatim() {
        val cueText = "REM GENRE Rock" + '\u0000' + "TRACK 01 AUDIO"
        val tail = apeFooterBlock(listOf(textItem("Cuesheet", cueText)))
        val tags = ApeV2FrameDecoder.decode(tail)!!
        assertEquals(
            "cuesheet is exempt from normalizeTagText — embedded NUL must survive verbatim",
            cueText,
            tags.cueSheetRaw,
        )
    }

    /**
     * Negative control (load-bearing — proves [U1_bulk_Artist_embedded_control_byte_is_stripped]
     * is not vacuous): the raw un-normalized value ("Ro" + 0x01 + "ck") is a non-empty,
     * non-"Rock" 5-character string — confirming the stripped "Rock" result in the
     * sibling test is attributable to normalizeTagText, not to accidental pass-through.
     */
    @Test
    fun U1_bulk_control_byte_negative_control_raw_value_differs_from_normalized() {
        val rawValue = "Ro" + '\u0001' + "ck"
        assertEquals(5, rawValue.length)
        assertNotEquals(
            "sanity: the raw (unnormalized) value must differ from the normalized result " +
                "the sibling test asserts",
            "Rock",
            rawValue,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U1 real-decoder proof (streaming streamingWalk path via decodeWalker) —
    // symmetric with the bulk path above. Exercises the walker's UTF8/LOCATOR
    // item branch (ApeV2FrameDecoder.kt streamingWalk), a DIFFERENT
    // code path than decodeInternal even though the normalizeTagText call site
    // is textually adjacent in the source.
    // ─────────────────────────────────────────────────────────────────────────

    private fun apeFooterBlockBytes(items: List<ByteArray>): ByteArray = apeFooterBlock(items)

    private fun withApeFile(tailBytes: ByteArray, block: (java.nio.channels.FileChannel, Long) -> Unit) {
        val temp = java.io.File.createTempFile("apev2-u1-walker-test", ".bin").apply { deleteOnExit() }
        try {
            temp.writeBytes(tailBytes)
            java.io.RandomAccessFile(temp, "r").use { raf -> block(raf.channel, raf.length()) }
        } finally {
            temp.delete()
        }
    }

    @Test
    fun U1_streaming_Title_NUL_joined_multi_value_collapses_to_first_segment() {
        val value = "Rock" + '\u0000' + "Rock (Remastered)"
        val tail = apeFooterBlockBytes(listOf(textItem("Title", value)))
        withApeFile(tail) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)!!
            assertEquals(
                "U1 streaming path: NUL-joined multi-value Title must collapse to first segment",
                "Rock",
                tags.title,
            )
        }
    }

    @Test
    fun U1_streaming_Artist_embedded_control_byte_is_stripped() {
        val value = "Ro" + '\u0001' + "ck"
        val tail = apeFooterBlockBytes(listOf(textItem("Artist", value)))
        withApeFile(tail) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)!!
            assertEquals(
                "U1 streaming path: embedded control byte must be stripped by normalizeTagText",
                "Rock",
                tags.artist,
            )
        }
    }

    @Test
    fun U1_streaming_cuesheet_is_exempt_NUL_join_survives_verbatim() {
        val cueText = "REM GENRE Rock" + '\u0000' + "TRACK 01 AUDIO"
        val tail = apeFooterBlockBytes(listOf(textItem("Cuesheet", cueText)))
        withApeFile(tail) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)!!
            assertEquals(
                "cuesheet is exempt from normalizeTagText on the streaming path too",
                cueText,
                tags.cueSheetRaw,
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U3 year-guard proof — Rite of the Single Tongue — G1/U3 (Logis P0 closure).
    // extractYear (private) is only reachable via the public decode()/decodeWalker()
    // entry points' "Year"/"Date" item dispatch. Pins the out-of-range/in-range
    // boundary at the real extractYear call site.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun U3_year_0042_out_of_plausible_range_returns_null() {
        val tail = apeFooterBlock(listOf(textItem("Year", "0042")))
        assertNull(
            "U3: a 4-digit run parsing to 42 is out of the 1000..9999 plausible-year range",
            ApeV2FrameDecoder.decode(tail)!!.year,
        )
    }

    @Test
    fun U3_year_1998_in_range_survives() {
        val tail = apeFooterBlock(listOf(textItem("Year", "1998")))
        assertEquals(1998, ApeV2FrameDecoder.decode(tail)!!.year)
    }

    @Test
    fun U3_date_key_0042_out_of_plausible_range_returns_null() {
        // "Date" is an alias for "Year" in the canonical-key dispatch.
        val tail = apeFooterBlock(listOf(textItem("Date", "0042")))
        assertNull(ApeV2FrameDecoder.decode(tail)!!.year)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Trued Obverse — Gate 2. `Cover Art (Back)` independent capture
    // (revives Rite of the Graven Verso, Gate A).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `gate 2 — Cover Art (Back) decodes into pictureBack, independent of front`() {
        val frontDesc = "front.jpg".toByteArray(Charsets.UTF_8)
        val frontMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val frontValue = ByteArrayOutputStream().apply { write(frontDesc); write(0); write(frontMagic) }.toByteArray()

        val backDesc = "back.jpg".toByteArray(Charsets.UTF_8)
        val backMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0x00)
        val backValue = ByteArrayOutputStream().apply { write(backDesc); write(0); write(backMagic) }.toByteArray()

        val tail = apeFooterBlock(
            listOf(binaryItem("Cover Art (Front)", frontValue), binaryItem("Cover Art (Back)", backValue)),
        )
        val tags = ApeV2FrameDecoder.decode(tail, tailFileOffset = 500L)!!

        assertNotNull(tags.picture)
        assertEquals("front.jpg", tags.picture!!.description)

        assertNotNull("pictureBack must be independently decoded", tags.pictureBack)
        assertEquals("back.jpg", tags.pictureBack!!.description)
        assertEquals(backMagic.size, tags.pictureBack!!.size)
    }

    @Test
    fun `gate 2 — Cover Art (Back) only, front stays null (no GV-13 fallthrough hazard)`() {
        val backDesc = "back.jpg".toByteArray(Charsets.UTF_8)
        val backMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val backValue = ByteArrayOutputStream().apply { write(backDesc); write(0); write(backMagic) }.toByteArray()

        val tail = apeFooterBlock(listOf(binaryItem("Cover Art (Back)", backValue)))
        val tags = ApeV2FrameDecoder.decode(tail)!!

        assertNull("no Cover Art (Front) key present — front stays null, correct by construction", tags.picture)
        assertNotNull(tags.pictureBack)
        assertEquals("back.jpg", tags.pictureBack!!.description)
    }
}
