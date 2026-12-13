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

private const val MILLIS_THRESHOLD = 1_000_000_000_000L  // ~Sep 2001 in ms; ~year 33658 in s

/**
 * Fallback semantics when [Song.dateModified] is unavailable (≤0 after unit normalization).
 *
 * - [DateAddedOnZero]: display-sort. Use [Song.dateAdded] so the row gets *some* ordering,
 *   even if the value is the wall-clock-stamped sentinel for SAF rows. Harmless UX.
 * - [SortToBottom]: canonical-election. Return 0L so the comparator drops to the next
 *   forge-witnessed axis (bitDepth/fileSize). Canonical election must NEVER tie-break
 *   on a non-witness value.
 */
internal enum class FallbackPolicy { DateAddedOnZero, SortToBottom }

/**
 * Canonical recency witness for a [Song], in seconds-since-epoch, clamped to [nowSec].
 *
 * Reads [Song.dateModified] (the filesystem witness) and normalizes the cross-leg
 * unit asymmetry — MS leg writes seconds, SAF leg writes raw COLUMN_LAST_MODIFIED
 * milliseconds — using a magnitude discriminator (any value > 10^12 is millis).
 *
 * Future-dated witnesses are clamped to [nowSec] so a single bad row cannot park
 * at the top of recency-ordered sorts.
 *
 * Used by:
 *   - [MusicRepository.sorted] — `SortMode.RECENT` and `SortMode.OLDEST` (Library), policy=DateAddedOnZero,
 *     via [recencyComparator].
 *   - The folder browser's track sort — `SortMode.RECENT` and `SortMode.OLDEST`, via [recencyComparator].
 *   - [MusicRepository.canonicalComparator] — `byDateModified`, policy=SortToBottom.
 *   - [com.voxmachinaaudio.player.data.resolver.LibraryPlaybackResolver.canonicalComparator] —
 *     `byDateModified`, policy=SortToBottom.
 *
 * SortMode policy bindings:
 *   - `SortMode.ALBUM_ARTIST` — sorts by [Song.effectiveAlbumArtist] (null/blank fallback to
 *     `artist`). `isUnknown` gate pushes `"<unknown>"` to bottom. Title tertiary tiebreak.
 *     Display/sort surfaces only — `effectiveAlbumArtist` must NOT be used for identity-tier
 *     consumers (dedup, refrain-key). Ingest-tier `albumArtist` raw field is the identity witness.
 */
internal fun recencyWitness(song: Song, nowSec: Long, policy: FallbackPolicy): Long {
    val raw = song.dateModified
    val seconds = if (raw > MILLIS_THRESHOLD) raw / 1000 else raw
    val witness = when {
        seconds > 0 -> seconds
        policy == FallbackPolicy.DateAddedOnZero -> song.dateAdded
        else -> 0L
    }
    return witness.coerceAtMost(nowSec)
}

/**
 * Comparator for the recency sort modes, keyed on [recencyWitness] with
 * [FallbackPolicy.DateAddedOnZero].
 *
 * [SortMode.RECENT] is descending (newest first); [SortMode.OLDEST] is ascending (oldest
 * first). Each is a true comparator in its own direction, never a reversed list, so under a
 * stable sort tracks with equal witnesses keep their incoming order in both directions.
 *
 * This is the single place a recency mode maps to a direction. Any other mode throws
 * [IllegalArgumentException].
 */
internal fun recencyComparator(mode: SortMode, nowSec: Long): Comparator<Song> = when (mode) {
    SortMode.RECENT -> compareByDescending { recencyWitness(it, nowSec, FallbackPolicy.DateAddedOnZero) }
    SortMode.OLDEST -> compareBy { recencyWitness(it, nowSec, FallbackPolicy.DateAddedOnZero) }
    else -> throw IllegalArgumentException("Not a recency sort mode: $mode")
}

/**
 * Returns a sort key for [name] with a leading "The " stripped if [enabled].
 *
 * Strips ONLY "The " (case-insensitive, single trailing space mandatory).
 * Preserves the rest of the string verbatim. Returns [name] unchanged when [enabled] is false.
 *
 * **Why only "The":** "The Beatles" is universally a Beatles record (definite article as
 * catalogue preface), but "A Tribe Called Quest" / "A Perfect Circle" / "An Pierlé" are
 * artist identities that genuinely START with the article. Stripping "A "/"An " is
 * user-surprising, so only "The" is stripped.
 *
 * The transform is sort-tier only — DISPLAY surfaces (Library Artists-tab row cells,
 * Now Playing labels, Sanctum/Codex/share-card/scrobble payloads, MediaSession metadata)
 * must continue to render the original [name].
 *
 * Only a leading "The" followed by a literal space is matched. Leading whitespace is NOT
 * stripped. Non-Latin first characters are passed through unchanged.
 *
 * Examples:
 *   articleAwareSortKey("The Beatles", true)         → "Beatles"
 *   articleAwareSortKey("The Beatles", false)        → "The Beatles"
 *   articleAwareSortKey("A Tribe Called Quest", true)→ "A Tribe Called Quest"   // "A" preserved
 *   articleAwareSortKey("An Pierlé", true)           → "An Pierlé"               // "An" preserved
 *   articleAwareSortKey("Theatre of Tragedy", true)  → "Theatre of Tragedy"     // NOT "atre of Tragedy"
 *   articleAwareSortKey("the beatles", true)         → "beatles"                // case-insensitive
 *   articleAwareSortKey("  The Beatles", true)       → "  The Beatles"          // leading whitespace NOT stripped
 *   articleAwareSortKey("Ä Band", true)              → "Ä Band"                 // non-Latin pass-through
 *   articleAwareSortKey("", true)                    → ""                       // empty string
 *   articleAwareSortKey("<unknown>", true)           → "<unknown>"              // no leading "The"
 */
internal fun articleAwareSortKey(name: String, enabled: Boolean): String {
    if (!enabled) return name
    return when {
        name.length > 4 && name.regionMatches(0, "The ", 0, 4, ignoreCase = true) -> name.substring(4)
        else -> name
    }
}
