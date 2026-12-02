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
 * Decoded fields from MP4 `moov.udta.meta.ilst` (iTunes-style metadata).
 *
 * `gnre` (numeric ID3v1-style index) and `©gen` (UTF-8 free text) both surface as
 * [genre]; the decoder applies `©gen`-wins precedence when both present.
 */
data class Mp4IlstTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val albumArtist: String?,
    val year: Int?,
    val comment: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val genre: String?,
    /** Composer from MP4 `©wrt` atom. Null when absent. */
    val composer: String? = null,
    /** Compilation flag from MP4 `cpil` atom (single-byte boolean). Null when absent. */
    val compilation: Boolean? = null,
    /**
     * BPM (beats-per-minute) from MP4 `tmpo` atom (16-bit big-endian unsigned).
     * Domain-restricted to 1..999 at decoder boundary; raw values 0 or
     * &gt; 999 collapse to null.
     */
    val bpm: Int? = null,
    /**
     * MusicBrainz release (album-level) id — rank 1 of the release-discriminator cascade.
     * Sourced from a `----` freeform atom with
     * `mean=com.apple.iTunes` (exact) and `name=MusicBrainz Album Id` (case-tolerant).
     * Null when absent.
     */
    val albumMbid: String? = null,
    /**
     * Release-media discriminator (e.g. `"CD"`, `"Vinyl"`, `"SACD"`) — rank 2 of the
     * discriminator cascade. Sourced from a `----` freeform atom with `name=MEDIA`
     * (case-tolerant). Null when absent.
     */
    val albumMedia: String? = null,
    /**
     * Release-version / subtitle discriminator — rank 3 of the discriminator cascade.
     * Sourced from a `----` freeform atom with `name=VERSION` or `name=SUBTITLE`
     * (case-tolerant). Null when absent.
     */
    val albumVersion: String? = null,
    /**
     * Catalog-number discriminator — rank 4 (weakest rung) of the discriminator cascade.
     * Sourced from a `----` freeform atom with `name=CATALOGNUMBER` (case-tolerant).
     * Null when absent.
     */
    val albumCatalogNumber: String? = null,
    /**
     * Release UPC/EAN barcode — rank 2 of the discriminator
     * cascade. Sourced from a `----` freeform atom with `mean=com.apple.iTunes` (exact)
     * and `name=BARCODE` (case-tolerant). Null when absent.
     */
    val albumBarcode: String? = null,
    /**
     * Record label / publisher, display-only (never enters the identity path). Sourced
     * from a `----` freeform atom with `name=LABEL` (case-tolerant). Null when absent.
     */
    val recordLabel: String? = null,
    /**
     * International Standard Recording Code (ISRC) — track-level identity witness.
     * Sourced from a `----` freeform atom with `mean=com.apple.iTunes` (exact) and
     * `name=ISRC` (case-tolerant). Null when absent.
     */
    val isrc: String? = null,
    /**
     * Original-release date witness. Sourced from a `----` freeform atom with
     * `mean=com.apple.iTunes` (exact) and `name=ORIGINALDATE` (case-tolerant) —
     * DISTINCT from [year], which reads the `©day` recording-year atom. Null
     * when absent.
     */
    val releaseDate: String? = null,
    /**
     * Discogs-style musical style/subgenre tag. Sourced from a `----` freeform
     * atom with `name=STYLE` (case-tolerant). Null when absent.
     */
    val style: String? = null,
    /**
     * Release-country witness. Sourced from a `----` freeform atom whose `name`
     * is the CANONICAL taglib atom `MusicBrainz Album Release Country` (with
     * spaces) — a different freeform name from the flat `RELEASECOUNTRY` key
     * the ID3v2/Vorbis arms use (mirror per-format, not unified). Null when
     * absent.
     */
    val country: String? = null,
    /**
     * Producer credit, display-only. Sourced from a `----` freeform atom with
     * `name=PRODUCER` (case-tolerant). Null when absent.
     */
    val producer: String? = null,
    /**
     * Engineer credit, display-only. Sourced from a `----` freeform atom with
     * `name=ENGINEER` (case-tolerant). Null when absent.
     */
    val engineer: String? = null,
    /**
     * Mixer credit, display-only. Sourced from a `----` freeform atom with
     * `name=MIXER` (case-tolerant). Null when absent.
     */
    val mixer: String? = null,
    /**
     * The `©lyr` atom's text as a [com.voxmachinaaudio.player.data.lyrics.LyricCandidate]
     * (at most one), verbatim — a passthrough, never read at scan time. Empty when absent or blank.
     */
    val lyricCandidates: List<com.voxmachinaaudio.player.data.lyrics.LyricCandidate> = emptyList(),
)

/**
 * Decoded audio-fidelity fields from MP4 `moov.trak.mdia.minf.stbl.stsd` +
 * `moov.trak.mdia.mdhd` (sample-description + media-header).
 *
 * [codec4cc] is the sample-description entry's codec 4CC (`mp4a`, `alac`, `fLaC`,
 * `mhm1`, etc.). [bitDepth] populated only for `alac` / `fLaC` (cookie-carried);
 * null for `mp4a` (AAC has no meaningful bit depth).
 */
data class Mp4Mp4aFidelity(
    val codec4cc: String,
    val sampleRate: Int?,
    val bitDepth: Int?,
    val channelCount: Int?,
    val durationMs: Long,
)
