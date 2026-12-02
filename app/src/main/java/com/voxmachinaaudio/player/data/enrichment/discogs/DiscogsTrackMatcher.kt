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
 * Matches ONE song to its own row within a Discogs release's `tracklist[]`.
 *
 * **FIDELITY GUARDRAIL (non-negotiable): "write
 * track#/disc#/title/artist ONLY on a confident match (exact title OR
 * unambiguous single position); low-confidence -> leave empty. A wrong
 * track number is worse than a missing one."** [match] returns `null`
 * (never a low-confidence guess) unless ONE of two independent signals is
 * unambiguous:
 *
 *  1. **Title-exact** — exactly ONE tracklist row's title normalizes
 *     (via [DiscogsTextSimilarity.normalize]) to the SAME
 *     string as the song's own current title. More than one row normalizing
 *     identically (a compilation with duplicate movement names, e.g. two
 *     "Intro" tracks) is NOT confident — ambiguous, refused.
 *  2. **Position-unambiguous** — the song's OWN current track number is
 *     known ([songExistingTrackNumber] non-null) and exactly ONE tracklist
 *     row's [DiscogsTrackPositionParser]-parsed position carries that SAME
 *     track number (disc number, when the song's own is also known, must
 *     also agree — an unparseable/ambiguous position row is simply excluded
 *     from the candidate set, never guessed at).
 *
 * Title-exact takes priority when BOTH signals independently resolve to the
 * SAME row (the common, reinforcing case) — [MatchBasis.TITLE_EXACT] is
 * reported. When they DISAGREE (title-exact points at one row, position at
 * a DIFFERENT row) this is treated as ambiguous — REFUSED — rather than
 * arbitrarily picking one, per the guardrail's own "wrong is worse than
 * missing" instruction.
 */
internal object DiscogsTrackMatcher {

    enum class MatchBasis { TITLE_EXACT, POSITION_UNAMBIGUOUS }

    fun match(
        songTitle: String?,
        songExistingTrackNumber: Int?,
        songExistingDiscNumber: Int?,
        tracklist: List<DiscogsTrackEntry>,
    ): DiscogsMatchedTrack? {
        if (tracklist.isEmpty()) return null

        val normalizedSongTitle = songTitle?.takeIf { it.isNotBlank() }
            ?.let(DiscogsTextSimilarity::normalize)
            ?.takeIf { it.isNotEmpty() }

        val titleExactMatches = if (normalizedSongTitle != null) {
            tracklist.filterIndexed { _, entry ->
                entry.title?.takeIf { it.isNotBlank() }
                    ?.let(DiscogsTextSimilarity::normalize) == normalizedSongTitle
            }
        } else {
            emptyList()
        }

        val positionMatches = if (songExistingTrackNumber != null && songExistingTrackNumber > 0) {
            tracklist.filter { entry ->
                val parsed = DiscogsTrackPositionParser.parse(entry.position) ?: return@filter false
                if (parsed.trackNumber != songExistingTrackNumber) return@filter false
                // Disc must agree too, WHEN the song's own disc number is
                // known — an unknown song-side disc number never excludes a
                // position match (most libraries are single-disc; a null
                // disc number is "unknown," not "disc 0").
                songExistingDiscNumber == null || songExistingDiscNumber == parsed.discNumber
            }
        } else {
            emptyList()
        }

        val titleUnambiguous = titleExactMatches.singleOrNull()
        val positionUnambiguous = positionMatches.singleOrNull()

        val (chosen, basis) = when {
            titleUnambiguous != null && positionUnambiguous != null -> {
                // Both signals resolved — must AGREE on the SAME row, else
                // ambiguous/refused (class KDoc).
                if (titleUnambiguous === positionUnambiguous) {
                    titleUnambiguous to MatchBasis.TITLE_EXACT
                } else {
                    return null
                }
            }
            titleUnambiguous != null -> titleUnambiguous to MatchBasis.TITLE_EXACT
            positionUnambiguous != null -> positionUnambiguous to MatchBasis.POSITION_UNAMBIGUOUS
            else -> return null
        }

        val parsedPosition = DiscogsTrackPositionParser.parse(chosen.position)
        return DiscogsMatchedTrack(
            entry = chosen,
            parsedPosition = parsedPosition,
            basis = basis,
        )
    }
}

/** One tracklist row from a Discogs `/releases/{id}` resource response —
 *  Discogs' own raw, unsplit fields. Public (not `internal`) — carried on
 *  [com.voxmachinaaudio.player.data.enrichment.network.DiscogsResourceResult.Resolved.tracklist],
 *  a public API surface. */
data class DiscogsTrackEntry(
    val position: String?,
    val title: String?,
    val artists: List<String>,
)

/**
 * One `extraartists[]` entry from a Discogs `/releases/{id}` resource
 * response. Discogs' own
 * raw, unsplit fields — [role] is free text (Discogs defines no fixed
 * role enum; [DiscogsMatchEngine.normalizeCredits] filters it through the
 * curated allow-list, never a blind pass-through); [tracks] is Discogs' own
 * free-text scope string — blank means "applies to the whole release",
 * non-blank names the specific tracklist position(s) this credit is scoped
 * to (same free-text grammar [DiscogsTrackPositionParser] already parses
 * one token of). Public (not `internal`) — carried on
 * [com.voxmachinaaudio.player.data.enrichment.network.DiscogsResourceResult.Resolved.extraArtists],
 * same visibility posture as [DiscogsTrackEntry].
 */
data class DiscogsExtraArtistEntry(
    val name: String,
    val role: String,
    val tracks: String,
)

/** [DiscogsTrackMatcher.match]'s confident-only result — this type is only
 *  ever constructed for a CONFIDENT match (class KDoc); a `null` return from
 *  [DiscogsTrackMatcher.match] is the "no confident match" case, not an
 *  instance of this type with a low-confidence marker. */
internal data class DiscogsMatchedTrack(
    val entry: DiscogsTrackEntry,
    /** Null when [entry]'s own `position` string did not itself parse (can
     *  only happen when [basis] is [DiscogsTrackMatcher.MatchBasis.TITLE_EXACT]
     *  — a position-basis match, by construction, always parsed the winning
     *  row's position already). Track/disc-number FILL uses this; title/
     *  artist FILL uses [entry] directly, independent of this being null. */
    val parsedPosition: DiscogsTrackPosition?,
    val basis: DiscogsTrackMatcher.MatchBasis,
)
