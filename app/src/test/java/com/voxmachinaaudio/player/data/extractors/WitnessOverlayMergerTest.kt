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

package com.voxmachinaaudio.player.data.extractors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Snapshot-corpus tests for [WitnessOverlayMerger] — Rite of the Gilded Lineage Phase 1.
 *
 * **C-I1 (snapshot byte-identity).** Pure-JVM unit tests with no [FidelityWitness] live
 * probe — each test constructs [WitnessOverlayMerger.Inputs] with a deterministic
 * [FidelityWitness] stub and asserts byte-identical [TrackMetadata] against the
 * pre-Confluence inline-cascade shape.
 *
 * **Scenario coverage (~20 cases per Open Question 2):** 2 representative scenarios ×
 * 9 I3a forge-owned extractors (DSF, DFF, FLAC, OGG, Opus, MP3, WAV, AIFF, MP4) + 2 ×
 * WavPack-DSD (the I3b extractor's DSD path; PCM-WavPack short-circuits to null
 * upstream of the merger per C-I7 and therefore has no merger call site to exercise).
 *
 * **Phase 2 contract (C-I3 atomic-within-merge).** Witnesses yield null; merger's
 * final fallback layer is removed; sentinels are banished from extractors. Downstream
 * `MediaAnnalist.buildEntity` (FS-walker path) and `arbitrateMsSeed` (MS-seed path) own
 * the blank-guard policy. Assertions in this file encode the Phase 2 nullable-output
 * shape; the same scenario corpus was asserted with sentinel-bearing shape at Phase 1
 * (see git history `b29742baf` for the pre-Attestation snapshot).
 */
class WitnessOverlayMergerTest {

    // ────────────────────────────────────────────────────────── helpers

    private fun fid(sr: Int? = 44_100, bd: Int? = 16, dur: Long = 60_000L) =
        FidelityWitness(sr, bd, dur)

    private fun blankText() = TextWitness(
        title = null, artist = null, album = null,
        year = null, trackNumber = null, discNumber = null,
        genre = null, albumArtist = null,
    )

    private fun text(
        title: String? = null, artist: String? = null, album: String? = null,
        year: Int? = null, trackNumber: Int? = null, discNumber: Int? = null,
        genre: String? = null, albumArtist: String? = null,
    ) = TextWitness(title, artist, album, year, trackNumber, discNumber, genre, albumArtist)

    private fun baseInputs(
        textOverlays: List<TextWitness> = emptyList(),
        pictureWitness: PictureWitness? = null,
        compressionType: String? = null,
        cueSheetRaw: String? = null,
        fidelity: FidelityWitness? = fid(),
        stem: String = "track-stem",
        mimeType: String = "audio/wav",
    ) = WitnessOverlayMerger.Inputs(
        stem = stem,
        mimeType = mimeType,
        fidelity = fidelity,
        textOverlays = textOverlays,
        pictureWitness = pictureWitness,
        compressionType = compressionType,
        cueSheetRaw = cueSheetRaw,
    )

    // ────────────────────────────────────────────────────── WAV (G6)

    /** WAV scenario 1: ID3 wins over LIST INFO when both present. */
    @Test
    fun wav_id3WinsOverListInfo() {
        val id3 = text(title = "Id3 Title", artist = "Id3 Artist", album = "Id3 Album", year = 2020)
        val info = text(title = "Info Title", artist = "Info Artist", album = "Info Album", year = 1990, trackNumber = 3)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(id3, info)))
        assertEquals("Id3 Title", r.title)
        assertEquals("Id3 Artist", r.artist)
        assertEquals("Id3 Album", r.album)
        assertEquals(2020, r.year)
        assertEquals(3, r.trackNumber) // ID3 didn't surface trackNumber here; LIST INFO fills it
    }

    /** WAV scenario 2: LIST INFO only — ID3 absent or blank. */
    @Test
    fun wav_listInfoOnly() {
        val info = text(title = "Wav Title", artist = "Wav Artist", album = "Wav Album")
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(info)))
        assertEquals("Wav Title", r.title)
        assertEquals("Wav Artist", r.artist)
        assertEquals("Wav Album", r.album)
    }

    // ───────────────────────────────────────────────────── AIFF (G7)

    /** AIFF scenario 1: ID3 supplies all; native chunks (no native album) ignored. */
    @Test
    fun aiff_id3FullCoverage() {
        val id3 = text(title = "AT", artist = "AA", album = "AAl", year = 2001)
        val native = text(title = "NT", artist = "NA", album = null, year = 1999)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(id3, native), mimeType = "audio/aiff"))
        assertEquals("AT", r.title)
        assertEquals("AA", r.artist)
        assertEquals("AAl", r.album)
        assertEquals(2001, r.year)
    }

    /** AIFF scenario 2: native NAME/AUTH only — album null (no native album chunk; Phase 2). */
    @Test
    fun aiff_nativeOnlyAlbumNull() {
        val native = text(title = "Nat Title", artist = "Nat Artist", album = null, year = 1985)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(native), mimeType = "audio/aiff"))
        assertEquals("Nat Title", r.title)
        assertEquals("Nat Artist", r.artist)
        assertNull(r.album) // Phase 2: merger emits null; downstream blank-guards
        assertEquals(1985, r.year)
    }

    // ────────────────────────────────────────────────────── MP3 (G5)

    /** MP3 scenario 1: ID3v2 wins outright (single-overlay-wins per G5 doctrine). */
    @Test
    fun mp3_id3v2Wins() {
        val id3v2 = text(title = "M3T", artist = "M3A", album = "M3Al", year = 2010, trackNumber = 5)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(id3v2), mimeType = "audio/mpeg",
            fidelity = fid(sr = 48_000, bd = null, dur = 180_000L)))
        assertEquals("M3T", r.title)
        assertEquals(5, r.trackNumber)
        assertNull(r.bitDepth) // MP3 is lossy
    }

    /** MP3 scenario 2: no overlay → null title/artist/album (Phase 2 contract; T-I1). */
    @Test
    fun mp3_blankGuard() {
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = emptyList(), mimeType = "audio/mpeg",
            fidelity = fid(sr = 44_100, bd = null, dur = 100L), stem = "song"))
        assertNull(r.title)
        assertNull(r.artist)
        assertNull(r.album)
        assertEquals(100L, r.durationMs)
    }

    // ────────────────────────────────────────────────────── FLAC (G2)

    /** FLAC scenario 1: Vorbis Comment populated; bitDepth threaded; cueSheetRaw passthrough. */
    @Test
    fun flac_vorbisCommentFull() {
        val vc = text(title = "FT", artist = "FA", album = "FAl", year = 1971)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(vc),
            cueSheetRaw = "FILE \"t.flac\" WAVE", mimeType = "audio/flac",
            fidelity = fid(sr = 96_000, bd = 24, dur = 240_000L)))
        assertEquals("FT", r.title)
        assertEquals(24, r.bitDepth)
        assertEquals("FILE \"t.flac\" WAVE", r.cueSheetRaw)
    }

    /** FLAC scenario 2: empty Vorbis Comment → null fields (Phase 2). */
    @Test
    fun flac_emptyVorbisComment() {
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(blankText()),
            mimeType = "audio/flac", stem = "untitled"))
        assertNull(r.title)
        assertNull(r.artist)
        assertNull(r.album)
    }

    // ────────────────────────────────────────────────────── OGG (G2)

    @Test
    fun ogg_vorbisCommentBasic() {
        val vc = text(title = "OT", artist = "OA", album = "OAl")
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(vc),
            mimeType = "audio/ogg", fidelity = fid(sr = 48_000, bd = null, dur = 0L)))
        assertEquals("OT", r.title)
        assertEquals(0L, r.durationMs)
    }

    @Test
    fun ogg_noOverlay() {
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = emptyList(),
            mimeType = "audio/ogg", stem = "track01"))
        assertNull(r.title) // Phase 2
        assertNull(r.artist)
        assertNull(r.album)
    }

    // ───────────────────────────────────────────────────── Opus (G2)

    @Test
    fun opus_vorbisCommentBasic() {
        val vc = text(title = "OpT", artist = "OpA", album = "OpAl")
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(vc),
            mimeType = "audio/opus", fidelity = fid(sr = 48_000, bd = null, dur = 0L)))
        assertEquals("OpT", r.title)
        assertEquals(48_000, r.sampleRate)
    }

    @Test
    fun opus_blankFallback() {
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = emptyList(),
            mimeType = "audio/opus", stem = "opus-stem"))
        assertNull(r.title) // Phase 2
        assertNull(r.artist)
    }

    // ────────────────────────────────────────────────────── DSF (HW G1)

    /** DSF P1: ID3v2 surfaces title/artist/album/year. DSF has no compressionType (I5). */
    @Test
    fun dsf_id3v2() {
        val id3 = text(title = "DSF Title", artist = "DSF Artist", album = "DSF Album", year = 1959)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(id3),
            compressionType = null, mimeType = "audio/x-dsf",
            fidelity = FidelityWitness(sampleRate = 2_822_400, bitDepth = null, durationMs = 240_000L)))
        assertEquals("DSF Title", r.title)
        assertNull(r.compressionType)
        assertNull(r.bitDepth)
    }

    /** DSF P3: container-only — no overlays; Phase 2 emits null for text fields. */
    @Test
    fun dsf_containerOnly() {
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = emptyList(),
            mimeType = "audio/x-dsf", stem = "dsf-track",
            fidelity = FidelityWitness(2_822_400, null, 300_000L)))
        assertNull(r.title)
        assertNull(r.artist)
        assertNull(r.album)
        assertEquals(2_822_400, r.sampleRate)
    }

    // ────────────────────────────────────────────────────── DFF (HW G1)

    /** DFF P2 DIIN: title/artist surfaced; album mined from sacd_extract COMT convention. */
    @Test
    fun dff_diin() {
        val diin = text(title = "DIIN Title", artist = "DIIN Artist", album = "Material X")
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(diin),
            compressionType = "DSD ", mimeType = "audio/x-dff",
            fidelity = FidelityWitness(2_822_400, null, 360_000L)))
        assertEquals("DIIN Title", r.title)
        assertEquals("Material X", r.album)
        assertEquals("DSD ", r.compressionType)
    }

    /** DFF P4 container-only — DST-compressed; CMPR 4CC plumbs through. Phase 2: null text. */
    @Test
    fun dff_containerOnlyDst() {
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = emptyList(),
            compressionType = "DST ", mimeType = "audio/x-dff", stem = "dst-track",
            fidelity = FidelityWitness(2_822_400, null, 360_000L)))
        assertNull(r.title)
        assertEquals("DST ", r.compressionType)
    }

    // ─────────────────────────────────────────────────── MP4 (HW G8)

    @Test
    fun mp4_ilstFullCoverage() {
        val ilst = text(title = "M4T", artist = "M4A", album = "M4Al", year = 2015,
            trackNumber = 7, discNumber = 1, genre = "Electronic", albumArtist = "VA")
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(ilst),
            mimeType = "audio/mp4", fidelity = fid(sr = 44_100, bd = null, dur = 200_000L)))
        assertEquals("M4T", r.title)
        assertEquals(7, r.trackNumber)
        assertEquals(1, r.discNumber)
        assertEquals("Electronic", r.genre)
        assertEquals("VA", r.albumArtist)
    }

    @Test
    fun mp4_emptyIlst() {
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = emptyList(),
            mimeType = "audio/mp4", stem = "raw-aac"))
        assertNull(r.title) // Phase 2
        assertNull(r.album)
    }

    // ─────────────────────────────────────────────── WavPack-DSD (FC G1)

    /** WavPack DSD scenario 1: APEv2 wins for text + cover. compressionType = "WVDSD". */
    @Test
    fun wavpack_apev2Full() {
        val ape = text(title = "WT", artist = "WA", album = "WAl", year = 2008,
            trackNumber = 2, discNumber = 1, genre = "Rock", albumArtist = "ArtistGroup")
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(ape),
            pictureWitness = PictureWitness(absoluteOffset = 12_345L, size = 4096),
            compressionType = "WVDSD", mimeType = "audio/x-wavpack", cueSheetRaw = "CUE-X",
            fidelity = FidelityWitness(2_822_400, null, 420_000L)))
        assertEquals("WT", r.title)
        assertEquals(12_345L, r.apicOffset)
        assertEquals("WVDSD", r.compressionType)
        assertEquals("CUE-X", r.cueSheetRaw)
    }

    /** WavPack DSD scenario 2: APEv2 absent; MMR fallback. */
    @Test
    fun wavpack_mmrFallback() {
        val mmr = text(title = "Mmr Title", artist = "Mmr Artist", album = "Mmr Album", year = 1995)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(mmr),
            compressionType = "WVDSD", mimeType = "audio/x-wavpack",
            fidelity = FidelityWitness(5_644_800, null, 300_000L)))
        assertEquals("Mmr Title", r.title)
        assertEquals(1995, r.year)
        assertEquals("WVDSD", r.compressionType)
        assertNull(r.apicOffset)
    }

    // ─────────────────────────────────────────── Cross-cutting invariants

    /** C-I4: tainted picture witness emits null offset+size. */
    @Test
    fun picture_taintedRefused() {
        val pic = PictureWitness(absoluteOffset = 100L, size = 200,
            tagLevelUnsyncApplied = true)
        val r = WitnessOverlayMerger.merge(baseInputs(pictureWitness = pic))
        assertNull(r.apicOffset)
        assertNull(r.apicSize)
    }

    /** C-I4: per-frame-unsync on APIC also refused. */
    @Test
    fun picture_perFrameUnsyncRefused() {
        val pic = PictureWitness(absoluteOffset = 100L, size = 200,
            perFrameUnsyncOnApic = true)
        val r = WitnessOverlayMerger.merge(baseInputs(pictureWitness = pic))
        assertNull(r.apicOffset)
    }

    /** C-I4: MP4 covr corrupt type indicator also refused. */
    @Test
    fun picture_mp4CovrCorruptTypeIndicatorRefused() {
        val pic = PictureWitness(absoluteOffset = 100L, size = 200,
            mp4CovrCorruptTypeIndicator = true)
        val r = WitnessOverlayMerger.merge(baseInputs(pictureWitness = pic))
        assertNull(r.apicOffset)
    }

    /** C-I6: null FidelityWitness yields sampleRate=null/bitDepth=null/durationMs=0L. */
    @Test
    fun fidelity_nullWitnessYieldsZeroAndNulls() {
        val r = WitnessOverlayMerger.merge(baseInputs(fidelity = null))
        assertNull(r.sampleRate)
        assertNull(r.bitDepth)
        assertEquals(0L, r.durationMs)
    }

    /** Per-extractor precedence verification: id3v2 → apev2 → id3v1 cascade for MP3. */
    @Test
    fun mp3_precedence_apev2FillsId3v1MissingFields() {
        // When extractor passes MULTIPLE overlays the merger DOES cascade field-by-field.
        // (MP3 in practice passes only one, per single-overlay-wins; this test pins the
        // merger's per-extractor-precedence shape for formats that DO cascade.)
        val apev2 = text(title = "ApeT", artist = null, album = "ApeAl", trackNumber = 3, genre = "Jazz")
        val id3v1 = text(title = "V1T", artist = "V1A", album = "V1Al", year = 1988, trackNumber = 9)
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(apev2, id3v1)))
        assertEquals("ApeT", r.title)       // APEv2 wins
        assertEquals("V1A", r.artist)        // APEv2 null → ID3v1 fills
        assertEquals("ApeAl", r.album)       // APEv2 wins
        assertEquals(1988, r.year)           // APEv2 missing → ID3v1 fills
        assertEquals(3, r.trackNumber)       // APEv2 wins
        assertEquals("Jazz", r.genre)        // APEv2 wins
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Wider Witness — four new fields cascade via firstNotNullOfOrNull
    // (mirrors existing per-field pattern for genre/albumArtist/etc.).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun ww_four_new_fields_cascade_via_firstNotNullOfOrNull() {
        val primary = TextWitness(
            title = "T", artist = "A", album = "Al",
            year = null, trackNumber = null, discNumber = null,
            genre = null, albumArtist = null,
            composer = "Composer Primary",
            compilation = null,
            bpm = 128,
            initialKey = null,
        )
        val secondary = TextWitness(
            title = null, artist = null, album = null,
            year = null, trackNumber = null, discNumber = null,
            genre = null, albumArtist = null,
            composer = "Composer Secondary",
            compilation = true,
            bpm = 140,
            initialKey = "Am",
        )
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(primary, secondary)))
        assertEquals("Composer Primary", r.composer) // primary wins
        assertEquals(true, r.compilation)             // primary null → secondary fills
        assertEquals(128, r.bpm)                      // primary wins
        assertEquals("Am", r.initialKey)              // primary null → secondary fills
    }

    @Test
    fun ww_four_new_fields_all_null_when_overlays_silent() {
        val empty = blankText()
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(empty)))
        org.junit.Assert.assertNull(r.composer)
        org.junit.Assert.assertNull(r.compilation)
        org.junit.Assert.assertNull(r.bpm)
        org.junit.Assert.assertNull(r.initialKey)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1. Four discriminator fields cascade
    // via firstNotNullOfOrNull (mirrors the Wider Witness four-field pattern above).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun sp_four_discriminator_fields_cascade_via_firstNotNullOfOrNull() {
        val primary = TextWitness(
            title = "T", artist = "A", album = "Al",
            year = null, trackNumber = null, discNumber = null,
            genre = null, albumArtist = null,
            albumMbid = "mb-id-primary",
            albumMedia = null,
            albumVersion = "Version Primary",
            albumCatalogNumber = null,
        )
        val secondary = TextWitness(
            title = null, artist = null, album = null,
            year = null, trackNumber = null, discNumber = null,
            genre = null, albumArtist = null,
            albumMbid = "mb-id-secondary",
            albumMedia = "CD",
            albumVersion = "Version Secondary",
            albumCatalogNumber = "CAT-001",
        )
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(primary, secondary)))
        assertEquals("mb-id-primary", r.albumMbid)       // primary wins
        assertEquals("CD", r.albumMedia)                 // primary null → secondary fills
        assertEquals("Version Primary", r.albumVersion)  // primary wins
        assertEquals("CAT-001", r.albumCatalogNumber)    // primary null → secondary fills
    }

    @Test
    fun sp_four_discriminator_fields_all_null_when_overlays_silent() {
        val empty = blankText()
        val r = WitnessOverlayMerger.merge(baseInputs(textOverlays = listOf(empty)))
        org.junit.Assert.assertNull(r.albumMbid)
        org.junit.Assert.assertNull(r.albumMedia)
        org.junit.Assert.assertNull(r.albumVersion)
        org.junit.Assert.assertNull(r.albumCatalogNumber)
    }
}
