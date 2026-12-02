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
 * Tests for [Mp4IlstDecoder].
 *
 * Campaign of the Honored Witnesses — G8.
 */
class Mp4IlstDecoderTest {

    private fun be4(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    /** Wrap [body] as an iTunes leaf-atom with the given 4CC. */
    private fun leaf(type: String, body: ByteArray): ByteArray {
        require(type.length == 4)
        val out = ByteArrayOutputStream()
        out.write(be4(8 + body.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    /** Build a `data` child atom: `[u32 size][4CC "data"][u32 typeIndicator][u32 locale]<payload>`. */
    private fun data(typeIndicator: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(be4(16 + payload.size))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(be4(typeIndicator))
        out.write(be4(0))                       // locale
        out.write(payload)
        return out.toByteArray()
    }

    private fun textLeaf(type: String, text: String): ByteArray =
        leaf(type, data(1, text.toByteArray(Charsets.UTF_8)))

    private fun trknLeaf(num: Int, total: Int = 0): ByteArray {
        val body = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        body.putShort(0)
        body.putShort(num.toShort())
        body.putShort(total.toShort())
        body.putShort(0)
        return leaf("trkn", data(0, body.array()))
    }

    private fun gnreLeaf(genreIndexPlusOne: Int): ByteArray {
        val body = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN)
        body.putShort(genreIndexPlusOne.toShort())
        return leaf("gnre", data(0, body.array()))
    }

    private fun ilst(vararg leaves: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        leaves.forEach { out.write(it) }
        return out.toByteArray()
    }

    /**
     * Build a `mean` or `name` child atom for a `----` freeform leaf: the flat iTunes
     * layout `[u32 size][4CC][u32 flags=0]<UTF-8 text>` — NOT wrapped in a nested `data`
     * child (unlike every other atom this decoder reads).
     *
     * Rite of the Sundered Pressing — Gate 1.
     */
    private fun freeformChild(type: String, text: String): ByteArray {
        require(type.length == 4)
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(be4(12 + textBytes.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(be4(0)) // flags
        out.write(textBytes)
        return out.toByteArray()
    }

    /**
     * Build a full `----` freeform leaf: `mean`/`name`/`data` children concatenated and
     * wrapped in the `----` leaf header. [meanText] defaults to the real Apple
     * reverse-DNS constant; pass a different string to exercise the exact-match rejection.
     *
     * Rite of the Sundered Pressing — Gate 1.
     */
    private fun freeformLeaf(
        nameText: String,
        valueText: String,
        meanText: String = "com.apple.iTunes",
    ): ByteArray {
        val children = ByteArrayOutputStream()
        children.write(freeformChild("mean", meanText))
        children.write(freeformChild("name", nameText))
        children.write(data(1, valueText.toByteArray(Charsets.UTF_8)).let {
            // data() builds a standalone `data` atom already correctly shaped for this
            // child position — write it verbatim.
            it
        })
        val childBytes = children.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(be4(8 + childBytes.size))
        out.write("----".toByteArray(Charsets.ISO_8859_1))
        out.write(childBytes)
        return out.toByteArray()
    }

    @Test
    fun text_atoms_decode_all_fields() {
        val body = ilst(
            textLeaf("©nam", "Title T"),
            textLeaf("©ART", "Artist A"),
            textLeaf("©alb", "Album B"),
            textLeaf("aART", "Album-Artist X"),
            textLeaf("©day", "2003"),
            textLeaf("©cmt", "Hello"),
            trknLeaf(3, 12),
            leaf("disk", data(0, byteArrayOf(0, 0, 0, 1, 0, 2, 0, 0))),
        )
        val tags = Mp4IlstDecoder.decode(body)
        assertNotNull(tags)
        assertEquals("Title T", tags!!.title)
        assertEquals("Artist A", tags.artist)
        assertEquals("Album B", tags.album)
        assertEquals("Album-Artist X", tags.albumArtist)
        assertEquals(2003, tags.year)
        assertEquals("Hello", tags.comment)
        assertEquals(3, tags.trackNumber)
        assertEquals(1, tags.discNumber)
    }

    @Test
    fun cday_iso_date_yields_year() {
        val body = ilst(textLeaf("©day", "2003-05-12"))
        assertEquals(2003, Mp4IlstDecoder.decode(body)!!.year)
    }

    @Test
    fun `G1-U3 cday leading-zero four-digit run is rejected, not admitted as year 42`() {
        // Rite of the Single Tongue — G1/U3: parseYear was previously UNGUARDED here
        // (text.take(4).toIntOrNull() with no range check), admitting "0042" as year 42.
        // Now routes through asValidYear -> null.
        val body = ilst(textLeaf("©day", "0042"))
        assertNull(Mp4IlstDecoder.decode(body)?.year)
    }

    @Test
    fun gnre_index_17_yields_rock() {
        // ID3v1 index 17 = Rock; gnre carries (index + 1) = 18.
        val body = ilst(gnreLeaf(18))
        assertEquals("Rock", Mp4IlstDecoder.decode(body)!!.genre)
    }

    @Test
    fun cgen_wins_over_gnre_per_i13() {
        val body = ilst(
            gnreLeaf(18),                                    // → "Rock"
            textLeaf("©gen", "Custom Genre"),
        )
        assertEquals("Custom Genre", Mp4IlstDecoder.decode(body)!!.genre)
    }

    @Test
    fun gnre_out_of_table_yields_null_genre_only() {
        val body = ilst(
            textLeaf("©nam", "T"),
            gnreLeaf(250),                                   // index 249 — out of table
        )
        val tags = Mp4IlstDecoder.decode(body)
        assertNotNull(tags)
        assertEquals("T", tags!!.title)
        assertNull(tags.genre)
    }

    @Test
    fun trkn_short_payload_yields_null_track() {
        val body = ilst(leaf("trkn", data(0, byteArrayOf(0, 0))))    // < 4 bytes
        val tags = Mp4IlstDecoder.decode(body)
        assertNull(tags)                                     // no other fields → null aggregate
    }

    @Test
    fun empty_ilst_returns_null() {
        assertNull(Mp4IlstDecoder.decode(ByteArray(0)))
        assertNull(Mp4IlstDecoder.decode(null))
    }

    @Test
    fun unknown_atoms_skipped_quietly() {
        val body = ilst(
            leaf("xxxx", byteArrayOf(1, 2, 3, 4)),
            textLeaf("©nam", "Real"),
        )
        assertEquals("Real", Mp4IlstDecoder.decode(body)!!.title)
    }

    // =========================================================================
    // aART (album-artist) C-I8 sentinel-guard tests — Rite of the Album's Banner
    // =========================================================================

    @Test
    fun aART_real_value_decoded() {
        val body = ilst(textLeaf("aART", "Pink Floyd"))
        assertEquals("Pink Floyd", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun aART_absent_albumArtist_is_null() {
        val body = ilst(textLeaf("©nam", "Title Only"))
        assertNull(Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun C_I8_aART_sentinel_unknown_angle_returns_null() {
        val body = ilst(textLeaf("©nam", "T"), textLeaf("aART", "<unknown>"))
        assertNull(
            "C-I8: <unknown> must not propagate as albumArtist via aART",
            Mp4IlstDecoder.decode(body)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_aART_sentinel_Unknown_Artist_returns_null() {
        val body = ilst(textLeaf("©nam", "T"), textLeaf("aART", "Unknown Artist"))
        assertNull(
            "C-I8: Unknown Artist must not propagate as albumArtist via aART",
            Mp4IlstDecoder.decode(body)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_aART_sentinel_none_angle_returns_null() {
        val body = ilst(textLeaf("©nam", "T"), textLeaf("aART", "<none>"))
        assertNull(
            "C-I8: <none> must not propagate as albumArtist via aART",
            Mp4IlstDecoder.decode(body)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_aART_sentinel_uppercase_returns_null() {
        val body = ilst(textLeaf("©nam", "T"), textLeaf("aART", "UNKNOWN ARTIST"))
        assertNull(
            "C-I8: UNKNOWN ARTIST (uppercase) must not propagate via aART",
            Mp4IlstDecoder.decode(body)!!.albumArtist,
        )
    }

    @Test
    fun C_I8_aART_sentinel_whitespace_padded_returns_null() {
        val body = ilst(textLeaf("©nam", "T"), textLeaf("aART", "  unknown  "))
        assertNull(
            "C-I8: '  unknown  ' (padded) must not propagate as albumArtist via aART",
            Mp4IlstDecoder.decode(body)!!.albumArtist,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Wider Witness — ©wrt / cpil / tmpo + ©gen sentinel + tmpo domain
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun WW_cwrt_composer_positive() {
        val body = ilst(textLeaf("©wrt", "J. S. Bach"))
        assertEquals("J. S. Bach", Mp4IlstDecoder.decode(body)!!.composer)
    }

    @Test
    fun WW_cpil_boolean_true() {
        val body = ilst(leaf("cpil", data(21, byteArrayOf(1))))
        assertEquals(true, Mp4IlstDecoder.decode(body)!!.compilation)
    }

    @Test
    fun WW_cpil_boolean_false() {
        val body = ilst(textLeaf("©nam", "T"), leaf("cpil", data(21, byteArrayOf(0))))
        assertEquals(false, Mp4IlstDecoder.decode(body)!!.compilation)
    }

    @Test
    fun WW_tmpo_in_range_positive() {
        // Big-endian u16: 128 → bytes 0x00, 0x80
        val body = ilst(leaf("tmpo", data(21, byteArrayOf(0x00, 0x80.toByte()))))
        assertEquals(128, Mp4IlstDecoder.decode(body)!!.bpm)
    }

    @Test
    fun WW_tmpo_out_of_domain_null() {
        // BE u16: 9999 → 0x27, 0x0F (filtered to null per C-I9 1..999)
        val body = ilst(textLeaf("©nam", "T"), leaf("tmpo", data(21, byteArrayOf(0x27, 0x0F))))
        assertNull(Mp4IlstDecoder.decode(body)!!.bpm)
    }

    @Test
    fun WW_cgen_watermark_returns_null() {
        val body = ilst(textLeaf("©gen", "heydj.pro"))
        // Decoder returns null on all-null aggregate per the existing aggregate guard,
        // so the empty-tag-set test isn't applicable; instead pair with a title so
        // aggregate returns a non-null Mp4IlstTags then assert genre is null.
        val body2 = ilst(textLeaf("©nam", "T"), textLeaf("©gen", "heydj.pro"))
        assertNull(Mp4IlstDecoder.decode(body2)!!.genre)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1. `----` freeform-atom walker:
    // mean=com.apple.iTunes EXACT / name=<key> case-tolerant. Nested-atom
    // (present/absent/blank) truth table.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SP_all_four_discriminators_null_when_absent() {
        val body = ilst(textLeaf("©nam", "T"))
        val tags = Mp4IlstDecoder.decode(body)!!
        assertNull(tags.albumMbid)
        assertNull(tags.albumMedia)
        assertNull(tags.albumVersion)
        assertNull(tags.albumCatalogNumber)
    }

    @Test
    fun SP_freeform_MusicBrainz_Album_Id_positive() {
        val body = ilst(freeformLeaf(nameText = "MusicBrainz Album Id", valueText = "abc-123"))
        assertEquals("abc-123", Mp4IlstDecoder.decode(body)!!.albumMbid)
    }

    @Test
    fun SP_freeform_name_case_tolerant_match() {
        // name IS case-tolerant (Linguistica P1 — tagger casing drifts).
        val body = ilst(freeformLeaf(nameText = "musicbrainz album id", valueText = "lower-case"))
        assertEquals("lower-case", Mp4IlstDecoder.decode(body)!!.albumMbid)
    }

    @Test
    fun SP_freeform_mean_exact_match_required_wrong_mean_rejected() {
        // mean IS exact-match (Apple reverse-DNS is a fixed protocol constant, not a
        // tagger-string convention) — a differently-cased or wrong mean must reject the
        // whole freeform atom, even though name matches.
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "MusicBrainz Album Id", valueText = "should-not-surface", meanText = "com.apple.itunes"),
        )
        assertNull(
            "mean must be EXACT-matched — a lowercase 'itunes' variant must not pass",
            Mp4IlstDecoder.decode(body)!!.albumMbid,
        )
    }

    @Test
    fun SP_freeform_MEDIA_positive() {
        val body = ilst(freeformLeaf(nameText = "MEDIA", valueText = "SACD"))
        assertEquals("SACD", Mp4IlstDecoder.decode(body)!!.albumMedia)
    }

    @Test
    fun SP_freeform_VERSION_positive() {
        val body = ilst(freeformLeaf(nameText = "VERSION", valueText = "Deluxe Edition"))
        assertEquals("Deluxe Edition", Mp4IlstDecoder.decode(body)!!.albumVersion)
    }

    @Test
    fun SP_freeform_SUBTITLE_alias_for_VERSION() {
        val body = ilst(freeformLeaf(nameText = "SUBTITLE", valueText = "Remastered"))
        assertEquals("Remastered", Mp4IlstDecoder.decode(body)!!.albumVersion)
    }

    @Test
    fun SP_freeform_CATALOGNUMBER_positive() {
        val body = ilst(freeformLeaf(nameText = "CATALOGNUMBER", valueText = "CAT-001"))
        assertEquals("CAT-001", Mp4IlstDecoder.decode(body)!!.albumCatalogNumber)
    }

    @Test
    fun SP_freeform_blank_value_collapses_to_null() {
        val body = ilst(textLeaf("©nam", "T"), freeformLeaf(nameText = "CATALOGNUMBER", valueText = ""))
        assertNull(Mp4IlstDecoder.decode(body)!!.albumCatalogNumber)
    }

    @Test
    fun SP_freeform_unrecognized_name_ignored() {
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "iTunNORM", valueText = "some normalization data"),
        )
        val tags = Mp4IlstDecoder.decode(body)!!
        assertNull(tags.albumMbid)
        assertNull(tags.albumMedia)
        assertNull(tags.albumVersion)
        assertNull(tags.albumCatalogNumber)
    }

    @Test
    fun SP_multiple_freeform_leaves_each_dispatch_independently() {
        val body = ilst(
            freeformLeaf(nameText = "MusicBrainz Album Id", valueText = "mb-id-1"),
            freeformLeaf(nameText = "MEDIA", valueText = "CD"),
            freeformLeaf(nameText = "VERSION", valueText = "Anniversary Edition"),
            freeformLeaf(nameText = "CATALOGNUMBER", valueText = "CAT-002"),
        )
        val tags = Mp4IlstDecoder.decode(body)!!
        assertEquals("mb-id-1", tags.albumMbid)
        assertEquals("CD", tags.albumMedia)
        assertEquals("Anniversary Edition", tags.albumVersion)
        assertEquals("CAT-002", tags.albumCatalogNumber)
    }

    @Test
    fun SP_freeform_coexists_with_standard_atoms() {
        val body = ilst(
            textLeaf("©nam", "Bocanada"),
            textLeaf("©ART", "Gustavo Cerati"),
            freeformLeaf(nameText = "MEDIA", valueText = "Vinyl"),
        )
        val tags = Mp4IlstDecoder.decode(body)!!
        assertEquals("Bocanada", tags.title)
        assertEquals("Gustavo Cerati", tags.artist)
        assertEquals("Vinyl", tags.albumMedia)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Marked Pressing — Gate 1. BARCODE/LABEL ride the same `----`
    // freeform-atom walker as the four Sundered Pressing discriminators.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun MP_both_null_when_absent() {
        val body = ilst(textLeaf("©nam", "T"))
        val tags = Mp4IlstDecoder.decode(body)!!
        assertNull(tags.albumBarcode)
        assertNull(tags.recordLabel)
    }

    @Test
    fun MP_freeform_BARCODE_positive() {
        val body = ilst(freeformLeaf(nameText = "BARCODE", valueText = "0888072364893"))
        assertEquals("0888072364893", Mp4IlstDecoder.decode(body)!!.albumBarcode)
    }

    @Test
    fun MP_freeform_BARCODE_name_case_tolerant_match() {
        val body = ilst(freeformLeaf(nameText = "barcode", valueText = "lower-case-name"))
        assertEquals("lower-case-name", Mp4IlstDecoder.decode(body)!!.albumBarcode)
    }

    @Test
    fun MP_freeform_BARCODE_mean_exact_match_required_wrong_mean_rejected() {
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "BARCODE", valueText = "should-not-surface", meanText = "com.apple.itunes"),
        )
        assertNull(
            "mean must be EXACT-matched — a lowercase 'itunes' variant must not pass",
            Mp4IlstDecoder.decode(body)!!.albumBarcode,
        )
    }

    @Test
    fun MP_freeform_LABEL_positive() {
        val body = ilst(freeformLeaf(nameText = "LABEL", valueText = "Sub Pop"))
        assertEquals("Sub Pop", Mp4IlstDecoder.decode(body)!!.recordLabel)
    }

    @Test
    fun MP_freeform_blank_value_collapses_to_null() {
        val body = ilst(textLeaf("©nam", "T"), freeformLeaf(nameText = "BARCODE", valueText = ""))
        assertNull(Mp4IlstDecoder.decode(body)!!.albumBarcode)
    }

    @Test
    fun MP_freeform_unrecognized_name_does_not_populate_BARCODE_or_LABEL() {
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "iTunNORM", valueText = "some normalization data"),
        )
        val tags = Mp4IlstDecoder.decode(body)!!
        assertNull(tags.albumBarcode)
        assertNull(tags.recordLabel)
    }

    @Test
    fun MP_multiple_freeform_leaves_each_dispatch_independently_alongside_sundered_pressing() {
        val body = ilst(
            freeformLeaf(nameText = "MusicBrainz Album Id", valueText = "mb-id-1"),
            freeformLeaf(nameText = "BARCODE", valueText = "0888072364893"),
            freeformLeaf(nameText = "LABEL", valueText = "Matador Records"),
            freeformLeaf(nameText = "MEDIA", valueText = "CD"),
        )
        val tags = Mp4IlstDecoder.decode(body)!!
        assertEquals("mb-id-1", tags.albumMbid)
        assertEquals("0888072364893", tags.albumBarcode)
        assertEquals("Matador Records", tags.recordLabel)
        assertEquals("CD", tags.albumMedia)
    }

    @Test
    fun MP_freeform_coexists_with_standard_atoms() {
        val body = ilst(
            textLeaf("©nam", "Bocanada"),
            textLeaf("©ART", "Gustavo Cerati"),
            freeformLeaf(nameText = "LABEL", valueText = "Sub Pop"),
        )
        val tags = Mp4IlstDecoder.decode(body)!!
        assertEquals("Bocanada", tags.title)
        assertEquals("Gustavo Cerati", tags.artist)
        assertEquals("Sub Pop", tags.recordLabel)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier α, Gate 2. ISRC rides
    // the same `----` freeform-atom walker as BARCODE/LABEL above
    // (mean=com.apple.iTunes exact, name=ISRC case-tolerant).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_isrc_null_when_absent() {
        val body = ilst(textLeaf("©nam", "T"))
        assertNull(Mp4IlstDecoder.decode(body)!!.isrc)
    }

    @Test
    fun AW_freeform_ISRC_positive() {
        val body = ilst(freeformLeaf(nameText = "ISRC", valueText = "USRC17607839"))
        assertEquals("USRC17607839", Mp4IlstDecoder.decode(body)!!.isrc)
    }

    @Test
    fun AW_freeform_ISRC_name_case_tolerant_match() {
        val body = ilst(freeformLeaf(nameText = "isrc", valueText = "lower-case-name"))
        assertEquals("lower-case-name", Mp4IlstDecoder.decode(body)!!.isrc)
    }

    @Test
    fun AW_freeform_ISRC_mean_exact_match_required_wrong_mean_rejected() {
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "ISRC", valueText = "should-not-surface", meanText = "com.apple.itunes"),
        )
        assertNull(
            "mean must be EXACT-matched — a lowercase 'itunes' variant must not pass",
            Mp4IlstDecoder.decode(body)!!.isrc,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier β, Gate 3. Six new
    // freeform-atom fields: ORIGINALDATE (distinct from ©day), STYLE, the
    // spaced "MusicBrainz Album Release Country" name, PRODUCER, ENGINEER, MIXER.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_tier_beta_null_when_absent() {
        val body = ilst(textLeaf("©nam", "T"))
        val tags = Mp4IlstDecoder.decode(body)!!
        assertNull(tags.releaseDate)
        assertNull(tags.style)
        assertNull(tags.country)
        assertNull(tags.producer)
        assertNull(tags.engineer)
        assertNull(tags.mixer)
    }

    @Test
    fun AW_freeform_ORIGINALDATE_positive() {
        val body = ilst(freeformLeaf(nameText = "ORIGINALDATE", valueText = "1987-07-15"))
        assertEquals("1987-07-15", Mp4IlstDecoder.decode(body)!!.releaseDate)
    }

    @Test
    fun `AW_ORIGINALDATE_type_widening -- freeform ORIGINALDATE populates releaseDate NOT year, day atom populates year NOT releaseDate`() {
        val originalDateBody = ilst(freeformLeaf(nameText = "ORIGINALDATE", valueText = "1987-07-15"))
        val originalDateTags = Mp4IlstDecoder.decode(originalDateBody)!!
        assertEquals("1987-07-15", originalDateTags.releaseDate)
        assertNull("freeform ORIGINALDATE must NOT populate the recording-year arm", originalDateTags.year)

        val dayBody = ilst(textLeaf("©day", "1985"))
        val dayTags = Mp4IlstDecoder.decode(dayBody)!!
        assertEquals(1985, dayTags.year)
        assertNull("©day must NOT populate the original-release-date arm", dayTags.releaseDate)
    }

    @Test
    fun AW_freeform_STYLE_positive() {
        val body = ilst(freeformLeaf(nameText = "STYLE", valueText = "IDM"))
        assertEquals("IDM", Mp4IlstDecoder.decode(body)!!.style)
    }

    @Test
    fun AW_freeform_country_spaced_canonical_atom_name_positive() {
        // MP4's canonical atom name for COUNTRY has SPACES — deliberately different
        // from the flat RELEASECOUNTRY key the ID3v2/Vorbis arms use.
        val body = ilst(freeformLeaf(nameText = "MusicBrainz Album Release Country", valueText = "UK"))
        assertEquals("UK", Mp4IlstDecoder.decode(body)!!.country)
    }

    @Test
    fun AW_freeform_country_flat_RELEASECOUNTRY_name_does_not_match() {
        // The MP4 arm must NOT also accept the flat ID3v2/Vorbis-style key name.
        // A title leaf keeps decode() non-null (an all-fields-null ilst body
        // returns null per the aggregate() guard) so the assertion actually
        // reaches the .country property rather than NPE-ing on a null decode.
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "RELEASECOUNTRY", valueText = "UK"),
        )
        assertNull(Mp4IlstDecoder.decode(body)!!.country)
    }

    @Test
    fun AW_freeform_PRODUCER_positive_not_TIPL_style() {
        val body = ilst(freeformLeaf(nameText = "PRODUCER", valueText = "Boards Of Canada"))
        assertEquals("Boards Of Canada", Mp4IlstDecoder.decode(body)!!.producer)
    }

    @Test
    fun AW_freeform_ENGINEER_positive() {
        val body = ilst(freeformLeaf(nameText = "ENGINEER", valueText = "Some Engineer"))
        assertEquals("Some Engineer", Mp4IlstDecoder.decode(body)!!.engineer)
    }

    @Test
    fun AW_freeform_MIXER_positive() {
        val body = ilst(freeformLeaf(nameText = "MIXER", valueText = "Some Mixer"))
        assertEquals("Some Mixer", Mp4IlstDecoder.decode(body)!!.mixer)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U1 real-decoder proof — Rite of the Single Tongue — G1/U1 (Logis P0 closure).
    // readTextLeaf (©nam/©ART/©alb/aART/©cmt/©wrt/©gen) and readFreeformLeaf's
    // VALUE child route through normalizeTagText. MP4 data-atom payloads are
    // length-prefixed (u32 size), NOT null-terminated, so an embedded NUL
    // genuinely survives into the string normalizeTagText receives.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun U1_nam_title_NUL_joined_multi_value_collapses_to_first_segment() {
        val value = "Rock" + '\u0000' + "Rock (Remastered)"
        val body = ilst(textLeaf("©nam", value))
        val tags = Mp4IlstDecoder.decode(body)!!
        assertEquals(
            "U1: NUL-joined multi-value ©nam must collapse to first non-blank segment",
            "Rock",
            tags.title,
        )
    }

    @Test
    fun U1_ART_artist_embedded_control_byte_is_stripped() {
        val value = "Ro" + '\u0001' + "ck"
        val body = ilst(textLeaf("©ART", value))
        val tags = Mp4IlstDecoder.decode(body)!!
        assertEquals(
            "U1: embedded control byte (0x01) in ©ART must be stripped by normalizeTagText",
            "Rock",
            tags.artist,
        )
    }

    @Test
    fun U1_freeform_VALUE_NUL_joined_multi_value_collapses_to_first_segment() {
        // The freeform VALUE (not name/mean, which are dispatch keys) is the
        // identity-text field — per Mp4IlstDecoder.readFreeformLeaf's KDoc, it feeds
        // syntheticAlbumId identically to ID3 TXXX.
        val value = "Deluxe" + '\u0000' + "Deluxe Edition"
        val body = ilst(freeformLeaf(nameText = "VERSION", valueText = value))
        val tags = Mp4IlstDecoder.decode(body)!!
        assertEquals(
            "U1: NUL-joined multi-value freeform VALUE must collapse to first segment",
            "Deluxe",
            tags.albumVersion,
        )
    }

    /**
     * Negative control (load-bearing — proves [U1_ART_artist_embedded_control_byte_is_stripped]
     * is not vacuous): the raw un-normalized value ("Ro" + 0x01 + "ck") is a non-empty,
     * non-"Rock" 5-character string — confirming the stripped "Rock" result in the
     * sibling test is attributable to normalizeTagText, not to accidental pass-through.
     */
    @Test
    fun U1_control_byte_negative_control_raw_value_differs_from_normalized() {
        val rawValue = "Ro" + '\u0001' + "ck"
        assertEquals(5, rawValue.length)
        org.junit.Assert.assertNotEquals(
            "sanity: the raw (unnormalized) value must differ from the normalized result " +
                "the sibling test asserts",
            "Rock",
            rawValue,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Unfurled Banner — Gate A.2. `----:...:ALBUMARTIST` freeform
    // alias arm + direct(aART)-vs-alias(freeform) precedence, resolved once in
    // aggregate() after the walk (I-UB-1, I-UB-6).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun UB_freeform_ALBUMARTIST_alias_positive_when_aART_absent() {
        val body = ilst(freeformLeaf(nameText = "ALBUMARTIST", valueText = "The Alias Band"))
        assertEquals("The Alias Band", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun UB_freeform_ALBUM_ARTIST_with_space_alias_recognized() {
        val body = ilst(freeformLeaf(nameText = "ALBUM ARTIST", valueText = "Space Variant"))
        assertEquals("Space Variant", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun UB_freeform_ALBUMARTIST_name_case_tolerant() {
        val body = ilst(freeformLeaf(nameText = "albumartist", valueText = "Lowercase Name Band"))
        assertEquals("Lowercase Name Band", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun UB_freeform_ALBUMARTIST_mean_exact_match_required_wrong_mean_rejected() {
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "ALBUMARTIST", valueText = "should-not-surface", meanText = "com.apple.itunes"),
        )
        assertNull(
            "mean must be EXACT-matched — a lowercase 'itunes' variant must not pass",
            Mp4IlstDecoder.decode(body)!!.albumArtist,
        )
    }

    // I-UB-1: 2x3 matrix — {direct-first, alias-first} x {direct real, direct
    // sentineled-to-null, direct raw-blank ""}.

    @Test
    fun IUB1_direct_first_direct_real_beats_alias_real() {
        val body = ilst(
            textLeaf("aART", "Direct Band"),
            freeformLeaf(nameText = "ALBUMARTIST", valueText = "Alias Band"),
        )
        assertEquals("Direct Band", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun IUB1_alias_first_direct_real_still_beats_alias_real() {
        val body = ilst(
            freeformLeaf(nameText = "ALBUMARTIST", valueText = "Alias Band"),
            textLeaf("aART", "Direct Band"),
        )
        assertEquals("Direct Band", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun IUB1_direct_sentineled_to_null_falls_through_to_alias() {
        val body = ilst(
            textLeaf("aART", "<unknown>"),
            freeformLeaf(nameText = "ALBUMARTIST", valueText = "Real Alias Band"),
        )
        assertEquals("Real Alias Band", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    @Test
    fun IUB1_direct_raw_blank_falls_through_to_alias() {
        // A raw-blank aART leaf is already collapsed to null by readTextLeaf's
        // normalizeTagText (ifBlank { null }) before aggregate()'s own
        // takeUnless{isBlank} runs — so this cell exercises the resolve-after-walk
        // fall-through end-to-end (direct absent-in-effect -> alias speaks), even
        // though the blank-collapse mechanics differ slightly from the ID3v2 arm
        // (which does not null-collapse blank until the post-walk resolution).
        val body = ilst(
            textLeaf("aART", ""),
            freeformLeaf(nameText = "ALBUMARTIST", valueText = "Real Alias Band"),
        )
        assertEquals("Real Alias Band", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }

    // I-UB-6: sentinel fires on the new freeform ALBUMARTIST arm.

    @Test
    fun IUB6_freeform_ALBUMARTIST_unknown_sentinel_with_direct_absent_resolves_null() {
        val body = ilst(
            textLeaf("©nam", "T"),
            freeformLeaf(nameText = "ALBUMARTIST", valueText = "<unknown>"),
        )
        assertNull(
            "I-UB-6: freeform ALBUMARTIST=<unknown> must be sentinel-filtered to null",
            Mp4IlstDecoder.decode(body)!!.albumArtist,
        )
    }

    @Test
    fun IUB6_freeform_ALBUMARTIST_Various_Artists_is_NOT_a_sentinel_and_passes_through() {
        val body = ilst(freeformLeaf(nameText = "ALBUMARTIST", valueText = "Various Artists"))
        assertEquals("Various Artists", Mp4IlstDecoder.decode(body)!!.albumArtist)
    }
}
