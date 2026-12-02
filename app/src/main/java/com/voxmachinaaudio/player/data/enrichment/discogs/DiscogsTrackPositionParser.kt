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

package com.voxmachinaaudio.player.data.enrichment.discogs

/**
 * Parses Discogs' free-text `tracklist[].position` field into a
 * disc/track-number pair.
 *
 * Discogs' own `position` field is
 * documented as free text, not a structured pair — real-world releases carry
 * at least three distinct conventions this parser recognizes, and
 * deliberately refuses everything else rather than guess:
 *
 *  1. **`"2-3"` (disc-track, CD/multi-disc convention)** — `disc=2, track=3`.
 *  2. **`"A1"` / `"B2"` / `"C3"` (vinyl side-letter convention)** — a single
 *     ASCII letter (side, A=1/B=2/C=3/...) followed by digits (track number
 *     within that side): `disc=<side ordinal>, track=<digits>`.
 *  3. **`"3"` (plain track number, single-disc convention)** — `disc=1,
 *     track=3` (single-disc releases carry no explicit disc marker at all;
 *     `disc=1` is the honest single-disc default, not a guess).
 *
 * **Everything else returns `null` — conservative, no fill rather than a
 * wrong guess ("a wrong track number is worse than a missing one").**
 * Explicitly refused, by design:
 *  - Sub-track / index positions (`"1.1"`, `"4a"` multi-letter/decimal forms) —
 *    ambiguous whether they name a distinct track or an index within one.
 *  - Multi-letter side markers (`"CD1"`, `"AA1"`) — `"CD1"` in particular
 *    reads as a DISC-only marker with no track number at all, not a side
 *    letter; guessing would risk a fabricated track number.
 *  - Ranges/lists (`"1,2"`, `"1&2"`) — names more than one track, not a
 *    single position this engine could sensibly fill DISC/TRACK from.
 *  - Blank/non-numeric free text (`"Video"`, `""`) — genuinely not a
 *    position.
 */
internal object DiscogsTrackPositionParser {

    /** `1..26` -> `'A'..'Z'` ordinal (vinyl side letter -> disc number). */
    private val DISC_TRACK_REGEX = Regex("^(\\d+)-(\\d+)$")
    private val VINYL_SIDE_REGEX = Regex("^([A-Za-z])(\\d+)$")
    private val PLAIN_TRACK_REGEX = Regex("^(\\d+)$")

    fun parse(position: String?): DiscogsTrackPosition? {
        val trimmed = position?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        DISC_TRACK_REGEX.matchEntire(trimmed)?.let { m ->
            val disc = m.groupValues[1].toIntOrNull() ?: return null
            val track = m.groupValues[2].toIntOrNull() ?: return null
            if (disc <= 0 || track <= 0) return null
            return DiscogsTrackPosition(discNumber = disc, trackNumber = track)
        }

        VINYL_SIDE_REGEX.matchEntire(trimmed)?.let { m ->
            val letter = m.groupValues[1].uppercase().first()
            val track = m.groupValues[2].toIntOrNull() ?: return null
            if (track <= 0) return null
            val disc = letter - 'A' + 1
            return DiscogsTrackPosition(discNumber = disc, trackNumber = track)
        }

        PLAIN_TRACK_REGEX.matchEntire(trimmed)?.let { m ->
            val track = m.groupValues[1].toIntOrNull() ?: return null
            if (track <= 0) return null
            // Single-disc convention — no explicit disc marker in the source
            // text means disc 1, an honest default (class KDoc bullet 3),
            // never a fabricated guess for a MULTI-disc release (those
            // releases carry an explicit "N-" prefix, matched above instead).
            return DiscogsTrackPosition(discNumber = 1, trackNumber = track)
        }

        // Everything else (sub-track, multi-letter, ranges, non-numeric) —
        // conservative refusal, class KDoc.
        return null
    }
}

/** One parsed Discogs tracklist position — [discNumber]/[trackNumber] both
 *  always non-null when this type is constructed at all (an unparseable
 *  position is [DiscogsTrackPositionParser.parse] returning `null` for the
 *  WHOLE result, never a partially-null instance of this type). */
internal data class DiscogsTrackPosition(
    val discNumber: Int,
    val trackNumber: Int,
)
