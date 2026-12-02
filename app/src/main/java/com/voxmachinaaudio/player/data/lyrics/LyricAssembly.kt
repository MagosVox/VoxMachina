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

package com.voxmachinaaudio.player.data.lyrics

/**
 * Candidate classification and the [LyricRead] assembly — pure, no I/O.
 *
 * The reader (`LibrarySyncManager.readLyricCandidatesForSong`) gathers the sidecar candidate
 * and the embedded candidates; this object ranks them (sidecar first), classifies
 * each through [LrcParser] / the `SYLT` path, and builds the one record both legs share:
 * the first source that yields a non-empty line is `primary`; `alternate` exists
 * only across the sidecar-versus-embedded split (see [assemble]).
 */
object LyricAssembly {

    /**
     * The reading rank of [carrier]: lower is read first. An **exhaustive `when` with no
     * `else`** — a new [LyricCarrier] fails to compile here until it is placed.
     * The Vorbis pair is `LYRICS` then `UNSYNCEDLYRICS`.
     */
    fun rank(carrier: LyricCarrier): Int = when (carrier) {
        LyricCarrier.SIDECAR_LRC -> 0
        LyricCarrier.ID3_SYLT -> 1
        LyricCarrier.ID3_USLT -> 2
        LyricCarrier.VORBIS_LYRICS -> 3
        LyricCarrier.VORBIS_UNSYNCEDLYRICS -> 4
        LyricCarrier.MP4_LYR -> 5
        LyricCarrier.APE_LYRICS -> 6
    }

    /**
     * Classifies one candidate; `null` when it yields no non-empty line.
     *
     * A candidate carrying [LyricCandidate.preSplit] (a format-2 `SYLT`) is timed by design:
     * its units are joined to lines ([SyltLines]) and it is [Lyrics.Synced] iff those lines
     * hold at least two distinct times (offset 0 — a `SYLT` has no `[offset:]`; the one rule is
     * [LrcParser.timed], shared with [LrcParser.parse]), else the same words are shown static.
     * Every other candidate — a text carrier, and a format-1 `SYLT` whose frame times are not
     * milliseconds — goes through [LrcParser.parse].
     */
    fun classify(candidate: LyricCandidate): Lyrics? {
        val units = candidate.preSplit ?: return LrcParser.parse(candidate.text)
        val timed = SyltLines.join(units)
        if (timed.isEmpty()) return null
        return LrcParser.timed(timed, offsetMs = 0L) ?: LrcParser.unsynced(timed.map { it.second })
    }

    /**
     * Assembles the [LyricRead] over [candidates] (any order; the sidecar candidate, when it
     * was read, is one of them). `null` when no candidate yields a non-empty line.
     *
     * Candidates are ranked by [rank] with a **stable** sort, so two candidates of one carrier
     * keep frame order. The first yielding one is `primary`.
     *
     * **`alternate`:** it exists
     * iff (1) the `primary` came from the sidecar ([LyricCarrier.SIDECAR_LRC]), (2) a yielding
     * EMBEDDED candidate exists — the first one in [rank] order — and (3) that candidate does NOT
     * render identically to the primary ([rendersIdentically]). A source means the listener's
     * own `.lrc` set against the file's own word; the two always carry distinct readout nouns.
     * When the primary is embedded, `alternate` is `null` whatever else the tag holds.
     *
     * **Within-embedded multiples** are unreachable by design —
     * SYLT + USLT in one tag, a second USLT (multi-language), Vorbis `LYRICS` +
     * `UNSYNCEDLYRICS` never make a swap; the [rank] order picks one.
     */
    fun assemble(candidates: List<LyricCandidate>): LyricRead? {
        val yielding = candidates
            .sortedBy { rank(it.carrier) }
            .mapNotNull { candidate -> classify(candidate)?.let { candidate.carrier to it } }
        val (primaryCarrier, primary) = yielding.firstOrNull() ?: return null
        val alternate = if (primaryCarrier == LyricCarrier.SIDECAR_LRC) {
            yielding.firstOrNull { it.first != LyricCarrier.SIDECAR_LRC }
                ?.takeUnless { rendersIdentically(primary, it.second) }
        } else {
            null
        }
        return LyricRead(
            primary = primary,
            primaryCarrier = primaryCarrier,
            alternate = alternate?.second,
            alternateCarrier = alternate?.first,
        )
    }

    /**
     * **Render-identity:** whether showing [a] or [b] would put the same thing in
     * front of the listener. True iff both are the same [Lyrics] kind (synced or static), the
     * sequences of their non-blank line texts after trimming are equal, and — for synced
     * texts — the effective time ([LrcParser.effectiveTimeMs], `max(0, timeMs + offsetMs)`,
     * each side at its own offset) of each such line is equal, line by line. Blank-only
     * differences (a blank stanza line, trailing blank lines) never count. There is NO
     * near-equality heuristic: a reformatted rip, or the same words at different times, is
     * two sources — a mistimed `.lrc` therefore keeps the correctly-timed tag reachable.
     */
    internal fun rendersIdentically(a: Lyrics, b: Lyrics): Boolean = when {
        a is Lyrics.Synced && b is Lyrics.Synced -> shown(a) == shown(b)
        a is Lyrics.Unsynced && b is Lyrics.Unsynced -> shown(a) == shown(b)
        else -> false
    }

    /** The non-blank trimmed lines of [lyrics], each with its effective time when synced. */
    private fun shown(lyrics: Lyrics): List<Pair<Long?, String>> {
        val offsetMs = (lyrics as? Lyrics.Synced)?.offsetMs
        return lyrics.lines
            .map { line -> line.text.trim() to line.timeMs }
            .filter { it.first.isNotEmpty() }
            .map { (text, timeMs) ->
                val effective = if (offsetMs != null && timeMs != null) LrcParser.effectiveTimeMs(timeMs, offsetMs) else null
                effective to text
            }
    }
}
