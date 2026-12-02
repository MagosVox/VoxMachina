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
 * Shared sentinel-detection utility for the **album-artist axis**.
 *
 * The forge refuses to propagate tagger-supplied placeholder strings as data on the
 * album-artist axis. When a decoder reads a value that — after trim + lowercase — matches
 * a known placeholder, [albumArtistOrNull] returns null. The downstream `?:`-cascade at
 * `MediaAnnalist.arbitrateMsSeed:867` then preserves the MS-supplied value (if any)
 * rather than clobbering it with the tagger's placeholder.
 *
 * **Sentinel set scope — album-artist axis ONLY.** Sentinel sets are field-specific:
 * genre, composer, conductor, sort-keys, and replaygain placeholders differ in vocabulary
 * and displacement weight. This set is also applied cross-axis to the genre axis
 * (alongside [WatermarkSentinels.genreOrNull]); a genre-axis-specific calibration is
 * reserved for if field evidence justifies. Composer / conductor / sort-keys / replaygain
 * sentinels remain unfiled — surface at need.
 *
 * The same album-artist set is also used on the CUE inflow's TRACK-artist leg, not just
 * the album-artist leg: [com.voxmachinaaudio.player.audio.metadata.CueSheet.findTrackForFile]
 * guards `trackArtist = performer ?: albumArtist` as a whole — a placeholder
 * arriving via CUE `PERFORMER` is caught the same way an unguarded `albumArtist`
 * fallback would be, since both legs key off the same field-specific vocabulary.
 *
 * **Four decoder consumers:** `Id3v2FrameDecoder` (TPE2/TP2), `VorbisCommentDecoder`
 * (ALBUMARTIST variants), `Mp4IlstDecoder` (aART), and `ApeV2FrameDecoder`
 * (albumartist / album artist) — all four consume this single utility, preventing
 * the silent-drift failure mode of two-private-constants spread across decoders.
 *
 * **Rule:** the forge faithfully speaks any value the tagger committed as DATA; it
 * refuses to mistake the tagger's PLACEHOLDER for data. This is distinct from the forge
 * not synthesizing values and from the rule against sentinel injection at arbitration —
 * it governs what the forge HEARS.
 */
internal object PlaceholderSentinels {

    /**
     * Canonical placeholder set for the album-artist axis.
     *
     * Strings are matched after [String.trim] + [String.lowercase], so the set contains
     * only canonical lowercased forms. Matching is therefore case-insensitive and
     * whitespace-insensitive at both ends.
     *
     * **NOT sentinels:**
     * `"various"` and `"various artists"` are semantic compilation-marker values that
     * taggers write deliberately. The forge speaks them faithfully. They are explicitly
     * excluded from this set to prevent future-fixup accidental inclusion.
     */
    val KNOWN_ALBUM_ARTIST: Set<String> = setOf(
        "<unknown>", "[unknown]", "unknown", "unknown artist",
        "<none>", "none", "n/a", "na",
    )

    /**
     * Returns null if [value], after trim + lowercase, is a known album-artist placeholder
     * sentinel. Otherwise returns [value] unchanged.
     *
     * The forge hears a sentinel as no-data rather than as data. Callers should pass the
     * already-decoded string (or null); null input passes through as null.
     *
     * **Blank strings pass through unchanged** — blank-string suppression is the caller's
     * responsibility. This function only guards against known sentinel strings; an empty or
     * whitespace-only value is NOT a sentinel and will be returned as-is.
     */
    fun albumArtistOrNull(value: String?): String? =
        value?.takeUnless { it.trim().lowercase() in KNOWN_ALBUM_ARTIST }
}
