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

/**
 * Decoded text/picture tags from an APEv2 footer block.
 *
 * Surfaced by [ApeV2FrameDecoder]. All fields nullable — APEv2 is sparse by convention;
 * absent items return null rather than blank strings. Trailing tail-types ([trackNumber] /
 * [discNumber]) parse from text like `"3"` or `"3/12"` (split on `/`, first segment via
 * [String.toIntOrNull]; non-numeric → null).
 *
 * [albumArtist] consolidates the casefold variants `"Album Artist"` / `"AlbumArtist"` /
 * `"Album artist"` to a single field (canonical-key folding in [ApeV2FrameDecoder]).
 *
 * [year] is parsed as the leading 4-digit numeric run within the `Year` item's text body;
 * null if no 4-digit run is present.
 */
data class ApeV2Tags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val year: Int?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val genre: String?,
    val albumArtist: String?,
    val picture: ApeV2Picture?,
    val cueSheetRaw: String?,
    /**
     * Composer from APEv2 `composer` item. Null when absent.
     *
     * Default-null preserves source compat for
     * the existing `decodeWalker` callers ([Mp3Extractor], [WavpackExtractor]).
     */
    val composer: String? = null,
    /**
     * Compilation flag from APEv2 `compilation` item. Accepts `"1"` / `"true"`
     * (case-insensitive) → true; other values → null.
     */
    val compilation: Boolean? = null,
    /**
     * BPM (beats-per-minute) from APEv2 `bpm` item. Parsed from text body; accepts
     * leading numeric portion before `.`. Domain-restricted to 1..999.
     */
    val bpm: Int? = null,
    /**
     * Initial musical key from APEv2 `initialkey` / `key` item. Null when absent.
     */
    val initialKey: String? = null,
    /**
     * MusicBrainz release (album-level) id from APEv2 `musicbrainz_albumid` item — rank 1
     * of the album-edition discriminator cascade. Null when absent.
     */
    val albumMbid: String? = null,
    /**
     * Release-media discriminator from APEv2 `media` item — rank 2 of the cascade. Null
     * when absent.
     */
    val albumMedia: String? = null,
    /**
     * Release-version / subtitle discriminator from APEv2 `version` / `subtitle` item —
     * rank 3 of the cascade. Null when absent.
     */
    val albumVersion: String? = null,
    /**
     * Catalog-number discriminator from APEv2 `catalognumber` item — rank 4 (weakest rung)
     * of the cascade. Null when absent.
     */
    val albumCatalogNumber: String? = null,
    /**
     * Release UPC/EAN barcode from APEv2 `barcode` item — rank 2 of the
     * discriminator cascade. Null when absent.
     */
    val albumBarcode: String? = null,
    /**
     * Record label / publisher, display-only (never enters the identity path). From
     * APEv2 `label` item (primary) or `publisher` item (alias, first-wins). Null when
     * absent.
     */
    val recordLabel: String? = null,
    /**
     * International Standard Recording Code (ISRC) from APEv2 `isrc` item — track-level
     * identity witness. Null when absent.
     */
    val isrc: String? = null,
    /**
     * Original-release date witness from APEv2 `Original Date` item — DISTINCT from
     * [year], which reads `year`/`date`. Null when absent.
     */
    val releaseDate: String? = null,
    /**
     * Discogs-style musical style/subgenre tag from APEv2 `Style` item. Null when absent.
     */
    val style: String? = null,
    /**
     * Release-country witness from APEv2 `Release Country` item. Null when absent.
     */
    val country: String? = null,
    /**
     * Producer credit, display-only, from APEv2 `Producer` item. Null when absent.
     */
    val producer: String? = null,
    /**
     * Engineer credit, display-only, from APEv2 `Engineer` item. Null when absent.
     */
    val engineer: String? = null,
    /**
     * Mixer credit, display-only, from APEv2 `Mixer` item. Null when absent.
     */
    val mixer: String? = null,
    /**
     * Back-cover picture from the APEv2 `Cover Art (Back)` binary item — the back-slot
     * twin of [picture]. Unlike the ID3v2/FLAC typed-picture-frame containers, APEv2
     * carries NO shared "picture type" field to route on — front and back are simply
     * two DISTINCT item keys (`Cover Art (Front)` / `Cover Art (Back)`), each decoded
     * and first-wins independently. There is no fallthrough hazard here:
     * a file carrying only `Cover Art (Back)` naturally leaves [picture] null (no
     * `Cover Art (Front)` key was ever found) and populates this field — correct by
     * construction, not by an added exclusion guard.
     */
    val pictureBack: ApeV2Picture? = null,
    /**
     * Every `Lyrics` item's text, verbatim, in item order — a passthrough like [cueSheetRaw]
     * (never merged, never normalised, never read at scan time). Empty when absent.
     */
    val lyricCandidates: List<com.voxmachinaaudio.player.data.lyrics.LyricCandidate> = emptyList(),
) {
    /** True when at least one text tag is non-blank. Mirrors [Id3v2Tags.hasUsableTags]. */
    fun hasUsableTags(): Boolean =
        !title.isNullOrBlank() || !artist.isNullOrBlank() || !album.isNullOrBlank()
}
