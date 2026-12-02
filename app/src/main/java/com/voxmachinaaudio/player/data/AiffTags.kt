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
 * Decoded native-text fields from AIFF/AIFF-C container chunks.
 *
 * Sources (one chunk apiece, no internal sub-chunk walk — chunk size IS the text length):
 *  - `NAME` → [title]
 *  - `AUTH` → [artist]
 *  - `(c) ` → [copyright] (used as year-source when a 4-digit year can be parsed; copyright text itself not surfaced)
 *  - `ANNO` → [comment]
 *
 * Text is ISO-8859-1 per AIFF spec, trailing whitespace trimmed (no null-terminator
 * convention — chunk size IS the length, unlike RIFF `LIST INFO`).
 *
 * Also carries [commFidelity] from the `COMM` chunk (sampleRate, sampleSize, AIFC
 * compression-type 4CC if FORM=AIFC; the 4CC is held for diagnostics only and is
 * NEVER routed to `TrackMetadata.compressionType`).
 */
data class AiffTags(
    val title: String?,
    val artist: String?,
    val year: Int?,
    val comment: String?,
    val commFidelity: AiffCommFidelity?,
) {
    fun hasUsableTags(): Boolean =
        !title.isNullOrBlank() || !artist.isNullOrBlank() || !comment.isNullOrBlank()
}

/**
 * Parsed audio-fidelity fields from an AIFF `COMM` chunk.
 *
 * @param sampleRate           decoded from the 80-bit IEEE-754 extended-float bytes.
 * @param bitDepth             `sampleSize` field — sample depth in bits.
 * @param numSampleFrames      total sample frames; used with [sampleRate] for duration.
 * @param numChannels          channel count (not surfaced on TrackMetadata; flows via SourceSpec at engine).
 * @param aifcCompressionType  AIFC compression-type 4CC if `FORM=AIFC` (e.g., `"NONE"`,
 *                             `"sowt"`, `"fl32"`); null for plain AIFF. **Diagnostics only —
 *                             never routed to `TrackMetadata.compressionType`.**
 * @param isPcmEquivalent      true for AIFF and for AIFC variants that decode as PCM
 *                             (`NONE`, `sowt`, `fl32`, `fl64`).
 */
data class AiffCommFidelity(
    val sampleRate: Int,
    val bitDepth: Int?,
    val numSampleFrames: Long,
    val numChannels: Int,
    val aifcCompressionType: String?,
    val isPcmEquivalent: Boolean,
)
