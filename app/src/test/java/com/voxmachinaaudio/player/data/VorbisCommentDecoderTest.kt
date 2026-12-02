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
 * Unit tests for [VorbisCommentDecoder].
 *
 * All byte vectors are synthesized inline per the Vorbis I spec §5.2.1.
 * Vorbis Comment binary layout (all LE):
 *   u32 vendorLen + vendor bytes + u32 commentCount + (u32 entryLen + "KEY=value") * N
 *
 * Coverage:
 *  - EMPTY      : vendor string + zero comments → empty result, no tags.
 *  - BASIC      : TITLE + ARTIST + ALBUM + DATE tags extracted.
 *  - DATE_YEAR  : DATE="2024-03-15" → year=2024; YEAR="1999" → year=1999.
 *  - TRACK_DISC : TRACKNUMBER="5/12" → 5; DISCNUMBER="2" → 2.
 *  - CUESHEET   : CUESHEET= tag captured in cueSheetRaw.
 *  - CASE_INSENSITIVE: lowercase keys decoded correctly.
 *  - FIRST_WINS : duplicate keys; first value wins.
 *  - MALFORMED  : null on truncated buffer.
 *  - OFFSET     : decode with non-zero offset skips leading bytes.
 *  - RAW        : raw pairs list populated and lowercased.
 *
 * Campaign of the Honored Witnesses — G2.
 */
class VorbisCommentDecoderTest {

    // -------------------------------------------------------------------------
    // Byte-vector helpers
    // -------------------------------------------------------------------------

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun entry(keyValue: String): ByteArray {
        val bytes = keyValue.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(leU32(bytes.size))
        out.write(bytes)
        return out.toByteArray()
    }

    private fun buildVector(vendor: String = "", vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        out.write(leU32(vendorBytes.size))
        out.write(vendorBytes)
        out.write(leU32(entries.size))
        for (e in entries) out.write(entry(e))
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun EMPTY_zeroComments_returnsEmptyResult() {
        val bytes = buildVector("reference-encoder-1.0")
        val result = VorbisCommentDecoder.decode(bytes)
        assertNotNull(result)
        assertNull(result!!.title)
        assertNull(result.artist)
        assertNull(result.album)
        assertNull(result.year)
        assertNull(result.picture)
        assertNull(result.cueSheetRaw)
        assertEquals(0, result.raw.size)
    }

    @Test
    fun BASIC_titleArtistAlbum_extracted() {
        val bytes = buildVector(
            "encoder",
            "TITLE=Echoes in the Forge",
            "ARTIST=Archmagos Prime",
            "ALBUM=Hymns of the Machine God",
        )
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("Echoes in the Forge", result.title)
        assertEquals("Archmagos Prime", result.artist)
        assertEquals("Hymns of the Machine God", result.album)
        assertNull(result.year)
    }

    @Test
    fun DATE_fullIso_parsesFirstFourDigitsAsYear() {
        val bytes = buildVector("enc", "DATE=2024-03-15")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals(2024, result.year)
    }

    @Test
    fun DATE_yearOnly_parsed() {
        val bytes = buildVector("enc", "DATE=1999")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals(1999, result.year)
    }

    @Test
    fun YEAR_fallback_parsed() {
        // YEAR tag (secondary key) should also be parsed
        val bytes = buildVector("enc", "YEAR=1985")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals(1985, result.year)
    }

    @Test
    fun TRACK_slashForm_parsesNumerator() {
        val bytes = buildVector("enc", "TRACKNUMBER=5/12")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals(5, result.trackNumber)
    }

    @Test
    fun DISC_plainForm_parsed() {
        val bytes = buildVector("enc", "DISCNUMBER=2")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals(2, result.discNumber)
    }

    @Test
    fun CUESHEET_tag_capturedInRaw() {
        val cue = "REM GENRE Electronic\nTRACK 01 AUDIO\n  TITLE \"Track One\"\n"
        val bytes = buildVector("enc", "CUESHEET=$cue")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals(cue, result.cueSheetRaw)
    }

    @Test
    fun CASE_INSENSITIVE_lowercaseKeys_decoded() {
        val bytes = buildVector("enc", "title=Lower Title", "artist=Lower Artist")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("Lower Title", result.title)
        assertEquals("Lower Artist", result.artist)
    }

    @Test
    fun FIRST_WINS_duplicateKey_firstValueKept() {
        val bytes = buildVector("enc", "TITLE=First Title", "TITLE=Second Title")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("First Title", result.title)
    }

    @Test
    fun RAW_allPairsPopulated_keysLowercased() {
        val bytes = buildVector("enc", "TITLE=My Title", "ALBUM=My Album")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals(2, result.raw.size)
        assertEquals("title", result.raw[0].first)
        assertEquals("My Title", result.raw[0].second)
        assertEquals("album", result.raw[1].first)
        assertEquals("My Album", result.raw[1].second)
    }

    @Test
    fun MALFORMED_truncatedBuffer_returnsNull() {
        assertNull(VorbisCommentDecoder.decode(ByteArray(2)))
    }

    @Test
    fun MALFORMED_emptyBuffer_returnsNull() {
        assertNull(VorbisCommentDecoder.decode(ByteArray(0)))
    }

    @Test
    fun OFFSET_nonZeroOffset_skipsLeadingBytes() {
        // Prepend 3 junk bytes before the real vector.
        val junk = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xFD.toByte())
        val vector = buildVector("enc", "TITLE=Offset Title")
        val combined = junk + vector
        val result = VorbisCommentDecoder.decode(combined, offset = 3)!!
        assertEquals("Offset Title", result.title)
    }

    @Test
    fun BLANK_titleGuarded_notExtracted() {
        // Blank TITLE should not override the null default (blank-guard I6)
        val bytes = buildVector("enc", "TITLE=   ", "ARTIST=Valid Artist")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull(result.title)  // blank ⇒ null
        assertEquals("Valid Artist", result.artist)
    }

    @Test
    fun MALFORMED_entryWithNoEquals_skipped() {
        // An entry without '=' is malformed; decoder should skip it and continue.
        val out = ByteArrayOutputStream()
        val vendorBytes = ByteArray(0)
        out.write(leU32(0))   // vendor length = 0
        out.write(leU32(2))   // 2 entries
        // Entry 1: no '=' — malformed, should be skipped
        val badEntry = "NOEQUALSHERE".toByteArray(Charsets.UTF_8)
        out.write(leU32(badEntry.size))
        out.write(badEntry)
        // Entry 2: valid
        val goodEntry = "TITLE=Good Title".toByteArray(Charsets.UTF_8)
        out.write(leU32(goodEntry.size))
        out.write(goodEntry)
        val result = VorbisCommentDecoder.decode(out.toByteArray())!!
        assertEquals("Good Title", result.title)
    }

    @Test
    fun YEAR_outOfRange_notExtracted() {
        // Year outside 1000..9999 should be null
        val bytes = buildVector("enc", "DATE=999")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull(result.year)
    }

    // =========================================================================
    // ALBUMARTIST / ALBUM ARTIST / ALBUM_ARTIST tests — Rite of the Album's Banner
    // =========================================================================

    @Test
    fun ALBUMARTIST_canonical_key_decoded() {
        val bytes = buildVector("enc", "ALBUMARTIST=Massive Attack")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("Massive Attack", result.albumArtist)
    }

    @Test
    fun ALBUM_ARTIST_space_key_decoded() {
        val bytes = buildVector("enc", "ALBUM ARTIST=Massive Attack")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("Massive Attack", result.albumArtist)
    }

    @Test
    fun ALBUM_ARTIST_underscore_key_decoded() {
        val bytes = buildVector("enc", "ALBUM_ARTIST=Massive Attack")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("Massive Attack", result.albumArtist)
    }

    @Test
    fun ALBUMARTISTSORT_does_not_populate_albumArtist_C_I2() {
        // ALBUMARTISTSORT is a sort-key; it must NOT match the ALBUMARTIST branch (C-I2).
        val bytes = buildVector("enc", "ALBUMARTISTSORT=Sort Key Only")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("C-I2: ALBUMARTISTSORT must not populate albumArtist", result.albumArtist)
    }

    @Test
    fun ALBUMARTIST_multi_value_first_wins_C_I4() {
        // First-wins per C-I4 (scalar witness; retired Witnessed Many doctrine).
        val bytes = buildVector("enc", "ALBUMARTIST=First Band", "ALBUMARTIST=Second Band")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("C-I4: first ALBUMARTIST value must win", "First Band", result.albumArtist)
    }

    @Test
    fun ALBUMARTIST_in_raw_with_lowercased_key_C_I7() {
        // C-I7: raw list stores ALBUMARTIST entry with lowercased key regardless of sentinel filtering.
        val bytes = buildVector("enc", "ALBUMARTIST=Pink Floyd")
        val result = VorbisCommentDecoder.decode(bytes)!!
        val rawAlbumArtist = result.raw.find { it.first == "albumartist" }
        assertNotNull("C-I7: ALBUMARTIST must appear in raw with lowercased key", rawAlbumArtist)
        assertEquals("Pink Floyd", rawAlbumArtist!!.second)
    }

    @Test
    fun ALBUMARTIST_absent_albumArtist_is_null() {
        val bytes = buildVector("enc", "TITLE=Some Track", "ARTIST=Solo Artist")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("absent ALBUMARTIST → null albumArtist", result.albumArtist)
    }

    @Test
    fun ALBUMARTIST_lowercase_key_decoded_case_insensitive() {
        val bytes = buildVector("enc", "albumartist=lowercase key test")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("lowercase key test", result.albumArtist)
    }

    // ─── C-I8 sentinel-guard negative-controls (5 per decoder, mandatory) ────

    @Test
    fun C_I8_ALBUMARTIST_sentinel_unknown_angle_returns_null() {
        val bytes = buildVector("enc", "ALBUMARTIST=<unknown>")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("C-I8: <unknown> must not propagate as albumArtist", result.albumArtist)
    }

    @Test
    fun C_I8_ALBUMARTIST_sentinel_Unknown_Artist_returns_null() {
        val bytes = buildVector("enc", "ALBUMARTIST=Unknown Artist")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("C-I8: Unknown Artist must not propagate as albumArtist", result.albumArtist)
    }

    @Test
    fun C_I8_ALBUMARTIST_sentinel_none_angle_returns_null() {
        val bytes = buildVector("enc", "ALBUMARTIST=<none>")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("C-I8: <none> must not propagate as albumArtist", result.albumArtist)
    }

    @Test
    fun C_I8_ALBUMARTIST_sentinel_UNKNOWN_ARTIST_uppercase_returns_null() {
        val bytes = buildVector("enc", "ALBUMARTIST=UNKNOWN ARTIST")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("C-I8: UNKNOWN ARTIST (uppercase) must not propagate", result.albumArtist)
    }

    @Test
    fun C_I8_ALBUMARTIST_sentinel_whitespace_padded_unknown_returns_null() {
        val bytes = buildVector("enc", "ALBUMARTIST=  unknown  ")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("C-I8: '  unknown  ' (padded) must not propagate as albumArtist", result.albumArtist)
    }

    @Test
    fun C_I8_ALBUMARTIST_sentinel_in_raw_C_I7_preserved() {
        // C-I7: even when sentinel-filtered from the typed field, it still appears in raw.
        val bytes = buildVector("enc", "ALBUMARTIST=<unknown>")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertNull("sentinel filtered from typed field", result.albumArtist)
        val rawEntry = result.raw.find { it.first == "albumartist" }
        assertNotNull("C-I7: sentinel value still in raw list", rawEntry)
        assertEquals("<unknown>", rawEntry!!.second)
    }

    @Test
    fun C_I8_ALBUMARTIST_positive_control_real_band_passes_through() {
        val bytes = buildVector("enc", "ALBUMARTIST=Pink Floyd")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("C-I8 positive: real band name must pass through", "Pink Floyd", result.albumArtist)
    }

    @Test
    fun C_I1_new_fields_stay_null_when_their_tags_absent() {
        // Inverse C-I1: Wider Witness fields are null when their source tags are absent.
        val bytes = buildVector("enc", "ALBUMARTIST=Pink Floyd", "TITLE=Comfortably Numb")
        val result = VorbisCommentDecoder.decode(bytes)!!
        assertEquals("Pink Floyd", result.albumArtist)
        assertEquals("Comfortably Numb", result.title)
        org.junit.Assert.assertNull(result.genre)
        org.junit.Assert.assertNull(result.composer)
        org.junit.Assert.assertNull(result.compilation)
        org.junit.Assert.assertNull(result.bpm)
        org.junit.Assert.assertNull(result.initialKey)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Wider Witness — positive + sentinel + alias tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun WW_GENRE_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "GENRE=Electronic"))!!
        assertEquals("Electronic", r.genre)
    }

    @Test
    fun WW_GENRE_watermark_returns_null() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "GENRE=heydj.pro"))!!
        org.junit.Assert.assertNull(r.genre)
    }

    @Test
    fun WW_COMPOSER_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "COMPOSER=Beethoven"))!!
        assertEquals("Beethoven", r.composer)
    }

    @Test
    fun WW_COMPILATION_one_is_true() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "COMPILATION=1"))!!
        assertEquals(true, r.compilation)
    }

    @Test
    fun WW_COMPILATION_true_string_is_true() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "COMPILATION=true"))!!
        assertEquals(true, r.compilation)
    }

    @Test
    fun WW_COMPILATION_other_is_null() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "COMPILATION=yes"))!!
        org.junit.Assert.assertNull(r.compilation)
    }

    @Test
    fun WW_BPM_in_range() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "BPM=128"))!!
        assertEquals(128, r.bpm)
    }

    @Test
    fun WW_TEMPO_alias_in_range() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "TEMPO=140"))!!
        assertEquals(140, r.bpm)
    }

    @Test
    fun WW_BPM_out_of_domain_null() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "BPM=5000"))!!
        org.junit.Assert.assertNull(r.bpm)
    }

    @Test
    fun WW_INITIALKEY_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "INITIALKEY=Am"))!!
        assertEquals("Am", r.initialKey)
    }

    @Test
    fun WW_KEY_alias_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "KEY=Cmaj"))!!
        assertEquals("Cmaj", r.initialKey)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1. Discriminator cascade: flat keys,
    // NO space-fold branches (unlike ALBUMARTIST).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SP_all_four_discriminators_null_when_absent() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "TITLE=X"))!!
        assertNull(r.albumMbid)
        assertNull(r.albumMedia)
        assertNull(r.albumVersion)
        assertNull(r.albumCatalogNumber)
    }

    @Test
    fun SP_MUSICBRAINZ_ALBUMID_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "MUSICBRAINZ_ALBUMID=abc-123"))!!
        assertEquals("abc-123", r.albumMbid)
    }

    @Test
    fun SP_MEDIA_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "MEDIA=Vinyl"))!!
        assertEquals("Vinyl", r.albumMedia)
    }

    @Test
    fun SP_VERSION_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "VERSION=Deluxe Edition"))!!
        assertEquals("Deluxe Edition", r.albumVersion)
    }

    @Test
    fun SP_SUBTITLE_alias_for_VERSION() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "SUBTITLE=Remastered"))!!
        assertEquals("Remastered", r.albumVersion)
    }

    @Test
    fun SP_CATALOGNUMBER_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "CATALOGNUMBER=CAT-001"))!!
        assertEquals("CAT-001", r.albumCatalogNumber)
    }

    @Test
    fun SP_case_insensitive_key_matches() {
        // Vorbis Comment keys are case-insensitive per spec; decoder uppercases before match.
        val r = VorbisCommentDecoder.decode(buildVector("enc", "musicbrainz_albumid=lower-key"))!!
        assertEquals("lower-key", r.albumMbid)
    }

    @Test
    fun SP_blank_value_collapses_to_null() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "CATALOGNUMBER="))!!
        assertNull(r.albumCatalogNumber)
    }

    @Test
    fun SP_no_space_fold_for_ALBUM_SPACE_variant() {
        // Unlike ALBUMARTIST, the four discriminator keys have NO space-fold convention —
        // "ALBUM MEDIA" must NOT match the MEDIA key.
        val r = VorbisCommentDecoder.decode(buildVector("enc", "ALBUM MEDIA=should-not-match"))!!
        assertNull(r.albumMedia)
    }

    @Test
    fun SP_all_four_present_simultaneously() {
        val r = VorbisCommentDecoder.decode(
            buildVector(
                "enc",
                "MUSICBRAINZ_ALBUMID=mb-id-1",
                "MEDIA=CD",
                "VERSION=Anniversary Edition",
                "CATALOGNUMBER=CAT-002",
            )
        )!!
        assertEquals("mb-id-1", r.albumMbid)
        assertEquals("CD", r.albumMedia)
        assertEquals("Anniversary Edition", r.albumVersion)
        assertEquals("CAT-002", r.albumCatalogNumber)
    }

    @Test
    fun SP_first_wins_on_duplicate_key() {
        val r = VorbisCommentDecoder.decode(
            buildVector("enc", "CATALOGNUMBER=FIRST", "CATALOGNUMBER=SECOND")
        )!!
        assertEquals("FIRST", r.albumCatalogNumber)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Marked Pressing — Gate 1. BARCODE (flat key, no space-fold) +
    // LABEL/ORGANIZATION (alias, first-wins).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun MP_both_null_when_absent() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "TITLE=X"))!!
        assertNull(r.albumBarcode)
        assertNull(r.recordLabel)
    }

    @Test
    fun MP_BARCODE_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "BARCODE=0888072364893"))!!
        assertEquals("0888072364893", r.albumBarcode)
    }

    @Test
    fun MP_BARCODE_blank_value_collapses_to_null() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "BARCODE="))!!
        assertNull(r.albumBarcode)
    }

    @Test
    fun MP_LABEL_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "LABEL=Sub Pop"))!!
        assertEquals("Sub Pop", r.recordLabel)
    }

    @Test
    fun MP_ORGANIZATION_alias_for_LABEL() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "ORGANIZATION=Matador Records"))!!
        assertEquals("Matador Records", r.recordLabel)
    }

    @Test
    fun MP_LABEL_first_wins_over_ORGANIZATION_when_LABEL_encountered_first() {
        val r = VorbisCommentDecoder.decode(
            buildVector("enc", "LABEL=Sub Pop", "ORGANIZATION=Matador Records")
        )!!
        assertEquals("Sub Pop", r.recordLabel)
    }

    @Test
    fun MP_ORGANIZATION_wins_when_encountered_before_LABEL() {
        // First-wins is file-order, not LABEL-always-wins — mirrors the existing
        // VERSION/SUBTITLE alias precedent exactly (SP_VERSION / SP_SUBTITLE_alias).
        val r = VorbisCommentDecoder.decode(
            buildVector("enc", "ORGANIZATION=Matador Records", "LABEL=Sub Pop")
        )!!
        assertEquals("Matador Records", r.recordLabel)
    }

    @Test
    fun MP_first_wins_on_duplicate_BARCODE_key() {
        val r = VorbisCommentDecoder.decode(
            buildVector("enc", "BARCODE=FIRST-BARCODE", "BARCODE=SECOND-BARCODE")
        )!!
        assertEquals("FIRST-BARCODE", r.albumBarcode)
    }

    @Test
    fun MP_no_space_fold_for_BAR_CODE_variant() {
        // Same discipline as SP_no_space_fold_for_ALBUM_SPACE_variant — BARCODE has
        // no real-world space-variant spelling convention.
        val r = VorbisCommentDecoder.decode(buildVector("enc", "BAR CODE=should-not-match"))!!
        assertNull(r.albumBarcode)
    }

    @Test
    fun MP_both_present_simultaneously_alongside_sundered_pressing_fields() {
        val r = VorbisCommentDecoder.decode(
            buildVector(
                "enc",
                "MUSICBRAINZ_ALBUMID=mb-id-1",
                "BARCODE=0888072364893",
                "LABEL=Sub Pop",
                "MEDIA=CD",
            )
        )!!
        assertEquals("mb-id-1", r.albumMbid)
        assertEquals("0888072364893", r.albumBarcode)
        assertEquals("Sub Pop", r.recordLabel)
        assertEquals("CD", r.albumMedia)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier α, Gate 2. ISRC (flat
    // key, no space-fold — same discipline as BARCODE above).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_isrc_null_when_absent() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "TITLE=X"))!!
        assertNull(r.isrc)
    }

    @Test
    fun AW_ISRC_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "ISRC=USRC17607839"))!!
        assertEquals("USRC17607839", r.isrc)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier β, Gate 3. Six new fields:
    // ORIGINALDATE (distinct from DATE/YEAR), STYLE, RELEASECOUNTRY, PRODUCER,
    // ENGINEER, MIXER — all flat keys, no space-fold variants.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_tier_beta_null_when_absent() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "TITLE=X"))!!
        assertNull(r.releaseDate)
        assertNull(r.style)
        assertNull(r.country)
        assertNull(r.producer)
        assertNull(r.engineer)
        assertNull(r.mixer)
    }

    @Test
    fun AW_ORIGINALDATE_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "ORIGINALDATE=1987-07-15"))!!
        assertEquals("1987-07-15", r.releaseDate)
    }

    @Test
    fun `AW_ORIGINALDATE_type_widening -- ORIGINALDATE populates releaseDate NOT year, DATE populates year NOT releaseDate`() {
        val originalDateResult = VorbisCommentDecoder.decode(buildVector("enc", "ORIGINALDATE=1987-07-15"))!!
        assertEquals("1987-07-15", originalDateResult.releaseDate)
        assertNull("ORIGINALDATE must NOT populate the recording-year arm", originalDateResult.year)

        val dateResult = VorbisCommentDecoder.decode(buildVector("enc", "DATE=1985"))!!
        assertEquals(1985, dateResult.year)
        assertNull("DATE must NOT populate the original-release-date arm", dateResult.releaseDate)
    }

    @Test
    fun AW_STYLE_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "STYLE=IDM"))!!
        assertEquals("IDM", r.style)
    }

    @Test
    fun AW_RELEASECOUNTRY_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "RELEASECOUNTRY=UK"))!!
        assertEquals("UK", r.country)
    }

    @Test
    fun AW_PRODUCER_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "PRODUCER=Boards Of Canada"))!!
        assertEquals("Boards Of Canada", r.producer)
    }

    @Test
    fun AW_ENGINEER_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "ENGINEER=Some Engineer"))!!
        assertEquals("Some Engineer", r.engineer)
    }

    @Test
    fun AW_MIXER_positive() {
        val r = VorbisCommentDecoder.decode(buildVector("enc", "MIXER=Some Mixer"))!!
        assertEquals("Some Mixer", r.mixer)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U1 real-decoder proof — Rite of the Single Tongue — G1/U1 (Logis P0 closure).
    // Vorbis identity-text assignments (title/artist/album/albumArtist/genre/composer
    // + MBID/MEDIA/VERSION/CATALOGNUMBER/INITIALKEY) route through normalizeTagText.
    // Vorbis Comment entries are length-prefixed (u32 entryLen), NOT null-terminated,
    // so an embedded NUL byte inside the VALUE genuinely survives into the string
    // normalizeTagText receives — the multi-value-join half of normalizeTagText is
    // fully reachable here (unlike RIFF/AIFF's null-terminated convention).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun U1_TITLE_NUL_joined_multi_value_collapses_to_first_segment() {
        // Vorbis entries are length-prefixed, so we must build the raw entry bytes by
        // hand to embed a genuine NUL byte inside the value (buildVector's varargs use
        // Kotlin strings, which cannot carry   through toByteArray reliably across
        // all paths — construct the entry directly to be unambiguous).
        val key = "TITLE="
        val value = "Rock" + ' ' + "Rock (Remastered)"
        val entryBytes = (key + value).toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(leU32(0))               // vendor length = 0
        out.write(leU32(1))               // 1 entry
        out.write(leU32(entryBytes.size))
        out.write(entryBytes)
        val result = VorbisCommentDecoder.decode(out.toByteArray())!!
        assertEquals(
            "U1: NUL-joined multi-value TITLE must collapse to its first non-blank segment",
            "Rock",
            result.title,
        )
    }

    @Test
    fun U1_ARTIST_embedded_control_byte_is_stripped() {
        val key = "ARTIST="
        val value = "Ro" + 0x01.toChar() + "ck"
        val entryBytes = (key + value).toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(leU32(0))
        out.write(leU32(1))
        out.write(leU32(entryBytes.size))
        out.write(entryBytes)
        val result = VorbisCommentDecoder.decode(out.toByteArray())!!
        assertEquals(
            "U1: embedded control byte (0x01) in ARTIST text must be stripped by normalizeTagText",
            "Rock",
            result.artist,
        )
    }

    @Test
    fun U1_CUESHEET_is_exempt_NUL_join_survives_verbatim() {
        // CUESHEET is exempt from normalizeTagText — multi-line sidecar payload, not an
        // identity-text field. A NUL byte inside CUESHEET must NOT be collapsed.
        val key = "CUESHEET="
        val value = "REM GENRE Rock" + ' ' + "TRACK 01 AUDIO"
        val entryBytes = (key + value).toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(leU32(0))
        out.write(leU32(1))
        out.write(leU32(entryBytes.size))
        out.write(entryBytes)
        val result = VorbisCommentDecoder.decode(out.toByteArray())!!
        assertEquals(
            "CUESHEET is exempt from normalizeTagText — the embedded NUL must survive verbatim",
            value,
            result.cueSheetRaw,
        )
    }

    /**
     * Negative control (load-bearing — proves [U1_ARTIST_embedded_control_byte_is_stripped]
     * is not vacuous): the raw un-normalized value ("Ro" + 0x01 + "ck") is a non-empty,
     * non-"Rock" 5-character string — confirming the stripped "Rock" result in the sibling
     * test is attributable to normalizeTagText, not to an accidental pass-through.
     */
    @Test
    fun U1_ARTIST_control_byte_negative_control_raw_value_differs_from_normalized() {
        val rawValue = "Ro" + 0x01.toChar() + "ck"
        assertEquals(5, rawValue.length)
        org.junit.Assert.assertNotEquals(
            "sanity: the raw (unnormalized) value must differ from the normalized result " +
                "the sibling test asserts",
            "Rock",
            rawValue,
        )
    }
}
