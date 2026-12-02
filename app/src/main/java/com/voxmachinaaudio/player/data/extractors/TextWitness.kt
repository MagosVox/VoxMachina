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

import com.voxmachinaaudio.player.data.Id3v2Tags

/**
 * One witness slice of text fields from a single tag source (ID3v2, APEv2, LIST INFO,
 * AIFF native chunks, Vorbis Comment, MP4 ilst, DSDIFF DIIN, etc.).
 *
 * **Contract:** fields are nullable; merger's final fallback layer
 * is absent; downstream `buildEntity` and `arbitrateMsSeed` apply the single blank-guard
 * site.
 *
 * Witness producers MUST NOT synthesize sentinels (`"<unknown>"`, filename-stem) into
 * these fields. Blank-string-vs-null discipline: a witness producing the
 * empty string `""` represents "the source said the field is empty, persist verbatim"; a witness producing `null` represents "the source had no witness for this
 * field" (cascade falls through to the next overlay).
 *
 * Convention: the per-extractor `toTextWitness()` adapters apply
 * `takeUnless { it.isBlank() }` so blank strings collapse to null at the witness
 * boundary — null-on-blank stays correct for "source had no real witness".
 */
data class TextWitness(
    val title: String?,
    val artist: String?,
    val album: String?,
    val year: Int?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val genre: String?,
    val albumArtist: String?,
    /**
     * Composer witness. Append-at-tail (positional-constructor discipline).
     * Default-null preserves source compat for
     * positional callers (including [WitnessOverlayMergerTest] test helper).
     */
    val composer: String? = null,
    /**
     * Compilation flag witness (nullable tri-state).
     */
    val compilation: Boolean? = null,
    /**
     * BPM (beats-per-minute) witness, domain-restricted 1..999 at decoder boundary.
     */
    val bpm: Int? = null,
    /**
     * Initial musical key witness.
     */
    val initialKey: String? = null,
    /**
     * MusicBrainz release (album-level) id witness — rank 1 of the
     * release discriminator cascade. Distinct from track-level `mbid`
     * ([com.voxmachinaaudio.player.data.db.SongEntity.mbid]) — never conflate.
     */
    val albumMbid: String? = null,
    /**
     * Release-media discriminator witness (e.g. `"CD"`, `"Vinyl"`, `"SACD"`) — rank 2 of
     * the release discriminator cascade.
     */
    val albumMedia: String? = null,
    /**
     * Release-version / subtitle discriminator witness (e.g. `"Deluxe Edition"`,
     * `"Remastered"`) — rank 3 of the release discriminator cascade.
     */
    val albumVersion: String? = null,
    /**
     * Catalog-number discriminator witness — rank 4 (weakest rung) of the
     * release discriminator cascade.
     */
    val albumCatalogNumber: String? = null,
    /**
     * Release UPC/EAN barcode witness — rank 2 of the release
     * discriminator cascade (inserted between `albumMbid` and `albumMedia` at the
     * consumer seam; this overlay carries the raw witness only).
     */
    val albumBarcode: String? = null,
    /**
     * Record label / publisher witness, display-only (never enters the identity path).
     */
    val recordLabel: String? = null,
    /**
     * International Standard Recording Code (ISRC) witness — track-level identity.
     */
    val isrc: String? = null,
    /**
     * Original-release date witness — DISTINCT from [year], which reads the recording
     * date family.
     */
    val releaseDate: String? = null,
    /**
     * Discogs-style musical style/subgenre tag witness.
     */
    val style: String? = null,
    /**
     * Release-country witness.
     */
    val country: String? = null,
    /**
     * Producer credit witness, display-only.
     */
    val producer: String? = null,
    /**
     * Engineer credit witness, display-only.
     */
    val engineer: String? = null,
    /**
     * Mixer credit witness, display-only.
     */
    val mixer: String? = null,
)

/**
 * Adapter — ID3v2 surfaces title, artist, album, year, trackNumber (TRCK),
 * discNumber (TPOS/TPA), albumArtist (TPE2/TP2, TXXX:ALBUMARTIST alias),
 * genre (TCON/TCO), composer (TCOM/TCM), compilation (TCMP/TCP), bpm (TBPM/TBP),
 * initialKey (TKEY/TKE).
 *
 * albumArtist + genre are decoded with sentinel-defense at the decoder boundary
 * (`PlaceholderSentinels.albumArtistOrNull` + `WatermarkSentinels.albumArtistOrNull`
 * for the album-artist axis; `WatermarkSentinels.genreOrNull` for the genre axis).
 *
 * **Lifted from `private` in [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor]
 * to `internal` here** so the Vorbis family
 * (FLAC/OGG/Opus) can reuse it as a second, fills-nulls-only overlay for a leading
 * ID3v2 tag ([com.voxmachinaaudio.player.data.LeadingId3Detector]). Mp3Extractor
 * continues to use this same function for its own single-overlay-wins ID3v2 path.
 */
internal fun Id3v2Tags.toTextWitnessId3v2(): TextWitness = TextWitness(
    title = title?.takeUnless { it.isBlank() },
    artist = artist?.takeUnless { it.isBlank() },
    album = album?.takeUnless { it.isBlank() },
    year = year,
    trackNumber = trackNumber,
    discNumber = discNumber,
    genre = genre?.takeUnless { it.isBlank() },
    albumArtist = albumArtist?.takeUnless { it.isBlank() },
    composer = composer?.takeUnless { it.isBlank() },
    compilation = compilation,
    bpm = bpm,
    initialKey = initialKey?.takeUnless { it.isBlank() },
    // Four discriminator fields from ID3v2
    // TXXX (desc-dispatched) / TMED (direct frame-id).
    albumMbid = albumMbid?.takeUnless { it.isBlank() },
    albumMedia = albumMedia?.takeUnless { it.isBlank() },
    albumVersion = albumVersion?.takeUnless { it.isBlank() },
    albumCatalogNumber = albumCatalogNumber?.takeUnless { it.isBlank() },
    // Two more fields from ID3v2 TXXX
    // (desc-dispatched) / TPUB (direct frame).
    albumBarcode = albumBarcode?.takeUnless { it.isBlank() },
    recordLabel = recordLabel?.takeUnless { it.isBlank() },
    // ISRC from ID3v2
    // TSRC (desc-dispatched-free direct frame) / TRC (v2.2 sibling).
    isrc = isrc?.takeUnless { it.isBlank() },
    // Six more fields
    // from ID3v2 TDOR/TORY (direct frame) / TXXX (desc-dispatched).
    releaseDate = releaseDate?.takeUnless { it.isBlank() },
    style = style?.takeUnless { it.isBlank() },
    country = country?.takeUnless { it.isBlank() },
    producer = producer?.takeUnless { it.isBlank() },
    engineer = engineer?.takeUnless { it.isBlank() },
    mixer = mixer?.takeUnless { it.isBlank() },
)
