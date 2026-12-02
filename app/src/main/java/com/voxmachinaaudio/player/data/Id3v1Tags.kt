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
 * Decoded text tags from an ID3v1 / ID3v1.1 footer block.
 *
 * Surfaced by [Id3v1FooterDecoder]. All fields nullable, for symmetry with [Id3v2Tags] /
 * [ApeV2Tags] and to enable identical [isNullOrBlank]-based predicate composition in
 * [hasUsableTags].
 *
 * Spec layout (128 bytes at end-of-file):
 *   0..2     "TAG"
 *   3..32    title   (30 bytes, ISO-8859-1, null/space padded)
 *   33..62   artist  (30 bytes)
 *   63..92   album   (30 bytes)
 *   93..96   year    (4 bytes, ASCII digits)
 *   97..126  comment (30 bytes — or 28 bytes + 0x00 + track-byte for ID3v1.1)
 *   127      genre   (single byte index into the well-known genre table)
 *
 * [trackNumber] is non-null only for the ID3v1.1 variant (comment[28]==0x00 AND
 * comment[29] != 0x00); the trailing comment byte is then reinterpreted as the
 * track index in 1..255.
 */
data class Id3v1Tags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val year: Int?,
    val trackNumber: Int?,
    val genre: String?,
    val comment: String?,
) {
    /** True when at least one of title/artist/album is non-blank. Mirrors [Id3v2Tags.hasUsableTags]. */
    fun hasUsableTags(): Boolean =
        !title.isNullOrBlank() || !artist.isNullOrBlank() || !album.isNullOrBlank()
}
