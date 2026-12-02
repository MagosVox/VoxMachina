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

package com.voxmachinaaudio.player.share

/**
 * Listener's Card payload struct.
 *
 * Immutable distillation of the Sanctum's current Ready-state, frozen at the
 * moment the listener confirms Strike-the-Seal. Every downstream stage
 * (render / write) consumes this struct by-value; never re-reads live state.
 *
 * Nothing on the card is signed: the snapshot is plain card content, and
 * every field below is rendered as it stands.
 *
 * **Variable-card-height architecture** — the card is 1080 px wide with a
 * natural content height; richer stats produce taller cards. This struct
 * therefore carries lists rather than top-1 scalars: top-N albums / artists
 * / tracks (typically 5 each), the full earned-laurel list, and a list of
 * DACs each with its own per-DAC laurels. The collector decides the caps;
 * the renderer renders everything supplied.
 *
 * All fields `val`; list fields defensive-copied at
 * init. Init-block invariants enforce non-finite-free doubles, non-negative
 * integers and a codepoint-clamped name.
 */
data class SanctumShareSnapshot(
    /** Listener-supplied name. R9 pipeline already applied. */
    val name: String,

    /** Unix epoch seconds when the snapshot was struck. NOT milliseconds. */
    val issued: Long,

    /** Sanctum-derived stats. */
    val stats: Stats,
) {
    init {
        require(name.isNotEmpty()) { "name must be non-empty" }
        require(name.codePointCount(0, name.length) <= MAX_NAME_CODEPOINTS) {
            "name exceeds $MAX_NAME_CODEPOINTS codepoints (got ${name.codePointCount(0, name.length)})"
        }
        require(issued >= 0) { "issued must be non-negative epoch seconds (got $issued)" }
    }

    /**
     * Vigil counters + top-N axis lists + hardware annal entries + earned
     * laurels.
     *
     * Field ordering here is doc-readability only.
     */
    data class Stats(
        val audibleHours: Double,
        val daysKindled: Int,
        val tracksHeardWhole: Int,
        val calendarStreakBest: Int,
        val bpStreakCurrent: Int,
        val bpStreakBest: Int,
        // ── Witnessed Audible (Sanctum §II) — format + fidelity histograms ──
        val formatRows: List<HistogramRow>,
        val fidelityRows: List<HistogramRow>,
        // ── Hardware Annal (Sanctum §III) — top-N DACs with per-DAC laurels ──
        val hardware: List<DacEntry>,
        val topAlbums: List<String>,
        val topArtists: List<String>,
        val topTracks: List<String>,
        val laurels: List<String>,
        /**
         * Parallel list to [laurels] — Codex-tone citation for each earned
         * laurel ("A decade of return …", etc.). Index-aligned with [laurels].
         * Citations are Codex-tone decoration; future Vox versions may rotate
         * the prose.
         * Default empty list (size-mismatch only checked when non-empty).
         */
        val laurelCitations: List<String> = emptyList(),
        /**
         * Parallel list to [laurels] — `LaurelColor.name` for each earned
         * laurel ("Gold", "Auramite", "WarmWhite", "Blue", "Cautionary").
         * Renderer resolves to a Compose Color token. Same decoration-not-
         * record contract as [laurelCitations].
         */
        val laurelColors: List<String> = emptyList(),
        /**
         * Parallel list to [laurels] — epoch-ms timestamp at which each laurel
         * was first conferred (`EarnedLaurel.conferredAt`). `null` entries denote
         * ranks conferred before dates were stamped (no stamp row in `sanctum_events`) — the renderer
         * omits the suffix line for these. Index-aligned with [laurels].
         * Default empty list (size-mismatch only checked when non-empty).
         */
        val laurelConferredAt: List<Long?> = emptyList(),
        /** Long Vigil: tracks begun (the Sanctum's "N of M" denominator). */
        val tracksStarted: Int = 0,
        /** Long Vigil: the current consecutive-day streak. */
        val calendarStreakCurrent: Int = 0,
        /** Long Vigil: the longest unbroken session, in milliseconds. */
        val longestSessionMs: Long = 0L,
        /** Long Vigil: Bit Perfect completions. */
        val bpCompletions: Int = 0,
        /** Long Vigil: tracks heard whole on the wayward roads (K10). */
        val waywardWholeTracks: Int = 0,
        /**
         * The masthead subtitle, uppercase, computed by the projection ("Ladder ranks
         * first": highest covenant ladder rank, else first wayward ladder rank, else the
         * first one-off, else "LISTENER").
         */
        val principalTitle: String = "LISTENER",
        /**
         * Parallel list to [laurels] — `EarnedLaurel.isWayward`; the card partitions
         * covenant from wayward by index (the laurel order stands).
         * Default empty (size-mismatch only checked when non-empty); empty reads as covenant.
         */
        val laurelIsWayward: List<Boolean> = emptyList(),
        /**
         * Parallel list to [laurels] — the Sanctum's stat line for each laurel (may be
         * empty text; the card omits an empty line).
         */
        val laurelStatLines: List<String> = emptyList(),
        /**
         * Parallel list to [laurels] — each ladder laurel's prior ranks in the Sanctum's
         * order (empty list for one-offs and first ranks).
         */
        val laurelPriorRanks: List<List<PriorRank>> = emptyList(),
    ) {
        /** Defensive copies — R8 freeze invariant against source-list mutation. */
        val formatRowsCopy: List<HistogramRow> = formatRows.toList()
        val fidelityRowsCopy: List<HistogramRow> = fidelityRows.toList()
        val topAlbumsCopy: List<String> = topAlbums.toList()
        val topArtistsCopy: List<String> = topArtists.toList()
        val topTracksCopy: List<String> = topTracks.toList()
        val hardwareCopy: List<DacEntry> = hardware.toList()
        val laurelsCopy: List<String> = laurels.toList()
        val laurelCitationsCopy: List<String> = laurelCitations.toList()
        val laurelColorsCopy: List<String> = laurelColors.toList()
        val laurelConferredAtCopy: List<Long?> = laurelConferredAt.toList()
        val laurelIsWaywardCopy: List<Boolean> = laurelIsWayward.toList()
        val laurelStatLinesCopy: List<String> = laurelStatLines.toList()
        val laurelPriorRanksCopy: List<List<PriorRank>> = laurelPriorRanks.map { it.toList() }

        init {
            require(audibleHours.isFinite()) { "audibleHours must be finite (got $audibleHours)" }
            require(audibleHours >= 0.0) { "audibleHours must be non-negative (got $audibleHours)" }
            require(daysKindled >= 0) { "daysKindled must be non-negative (got $daysKindled)" }
            require(tracksHeardWhole >= 0) { "tracksHeardWhole must be non-negative (got $tracksHeardWhole)" }
            require(calendarStreakBest >= 0) { "calendarStreakBest must be non-negative (got $calendarStreakBest)" }
            require(bpStreakCurrent >= 0) { "bpStreakCurrent must be non-negative (got $bpStreakCurrent)" }
            require(bpStreakBest >= 0) { "bpStreakBest must be non-negative (got $bpStreakBest)" }
            require(laurelCitations.isEmpty() || laurelCitations.size == laurels.size) {
                "laurelCitations must match laurels in length (got ${laurelCitations.size} vs ${laurels.size})"
            }
            require(laurelColors.isEmpty() || laurelColors.size == laurels.size) {
                "laurelColors must match laurels in length (got ${laurelColors.size} vs ${laurels.size})"
            }
            require(laurelConferredAt.isEmpty() || laurelConferredAt.size == laurels.size) {
                "laurelConferredAt must match laurels in length (got ${laurelConferredAt.size} vs ${laurels.size})"
            }
            require(laurelIsWayward.isEmpty() || laurelIsWayward.size == laurels.size) {
                "laurelIsWayward must match laurels in length (got ${laurelIsWayward.size} vs ${laurels.size})"
            }
            require(laurelStatLines.isEmpty() || laurelStatLines.size == laurels.size) {
                "laurelStatLines must match laurels in length (got ${laurelStatLines.size} vs ${laurels.size})"
            }
            require(laurelPriorRanks.isEmpty() || laurelPriorRanks.size == laurels.size) {
                "laurelPriorRanks must match laurels in length (got ${laurelPriorRanks.size} vs ${laurels.size})"
            }
            require(tracksStarted >= 0) { "tracksStarted must be non-negative (got $tracksStarted)" }
            require(calendarStreakCurrent >= 0) {
                "calendarStreakCurrent must be non-negative (got $calendarStreakCurrent)"
            }
            require(longestSessionMs >= 0L) { "longestSessionMs must be non-negative (got $longestSessionMs)" }
            require(bpCompletions >= 0) { "bpCompletions must be non-negative (got $bpCompletions)" }
            require(waywardWholeTracks >= 0) { "waywardWholeTracks must be non-negative (got $waywardWholeTracks)" }
            require(principalTitle.isNotEmpty()) { "principalTitle must be non-empty" }
        }
    }

    /**
     * One prior rank on a laurel's ladder — the Sanctum's
     * "Previous ranks attained" entry. [conferredAt] is epoch-ms, `null` for a pre-dating
     * crossing (shown as the bare label).
     */
    data class PriorRank(
        val label: String,
        val conferredAt: Long? = null,
    ) {
        init {
            require(label.isNotEmpty()) { "prior rank label must be non-empty" }
        }
    }

    /**
     * Single histogram row for §II Witnessed Audible — either a Format bucket
     * (FLAC, DSD, WAV, MP3 …) or a Fidelity bucket ("Bit Perfect",
     * "Lossless Processing", "DSP Active", "Heretical", "Penitent").
     *
     * `label` is the humanised display string produced by
     * `SanctumViewModel.fidelityDisplayLabel()` from the spine's verbatim
     * axis keys returned by
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.durationHistogramByAxis]
     * (covenant fidelity: BIT_PERFECT / LOSSLESS_PROCESSING / DSP_ACTIVE etc.)
     * or from the wayward axis sums (heretical_listening → "Heretical",
     * penitent_listening → "Penitent") — source vocabulary, transformed for
     * display. Format-axis labels pass through verbatim (FLAC / DSD / WAV / MP3 / …)
     * because the publisher vocabulary is already display-ready.
     *
     * The two wayward Fidelity labels ("Heretical", "Penitent") are set-apart
     * rows: road names only, NOT covenant policy values (no RenderFidelity
     * extension).
     *
     * Mirrors `HistogramRow` in the in-app `SanctumViewModel` but lives in
     * the share package so the snapshot module is self-contained.
     */
    data class HistogramRow(
        val label: String,
        val hours: Double,
        val sharePercent: Double,
    ) {
        init {
            require(label.isNotEmpty()) { "histogram row label must be non-empty" }
            require(hours.isFinite()) { "histogram row hours must be finite (got $hours)" }
            require(hours >= 0.0) { "histogram row hours must be non-negative (got $hours)" }
            require(sharePercent.isFinite()) { "histogram row sharePercent must be finite (got $sharePercent)" }
            require(sharePercent in 0.0..100.0) { "histogram row sharePercent must be 0..100 (got $sharePercent)" }
        }
    }

    /**
     * Single DAC entry in the Hardware Annal.
     *
     * Carries the DAC's name, its accumulated audible hours on this listener's
     * Sanctum, and any laurels the listener has earned WITH that specific DAC
     * (e.g. "Hallowed Vessel" for completing a DSD256 bit-perfect playback rite
     * on it).
     */
    data class DacEntry(
        val name: String,
        val hours: Double,
        val laurels: List<String>,
        /**
         * Parallel citations list — same contract as the listener-level
         * [Stats.laurelCitations] (decoration, not record). Index-aligned
         * with [laurels]. Empty list = no citations rendered (legacy callers).
         */
        val laurelCitations: List<String> = emptyList(),
        /**
         * Parallel colors list — `LaurelColor.name`. Same contract as
         * [Stats.laurelColors]. Renderer resolves to a Compose
         * Color token.
         */
        val laurelColors: List<String> = emptyList(),
        /**
         * Parallel list to [laurels] — epoch-ms timestamp at which each DAC
         * laurel was first conferred (`DacLaurel.conferredAt`). `null` entries
         * denote ranks conferred before dates were stamped (no stamp row in `sanctum_events`) —
         * the renderer omits the suffix line for these. Index-aligned with
         * [laurels]. Default empty list (size-mismatch only checked when
         * non-empty).
         */
        val laurelConferredAt: List<Long?> = emptyList(),
        /**
         * The Sanctum's DAC stat lines (top format, Bit Perfect
         * share, faults survived), in the Sanctum's order, absent ones omitted.
         */
        val statLines: List<String> = emptyList(),
        /**
         * The Sanctum DAC card's meta line, verbatim
         * ("{vid:pid}  ·  First bound {date}  ·  Last Seen {date}"). Empty = none.
         */
        val metaLine: String = "",
        /**
         * Parallel to [laurels]: each DAC laurel's prior ranks
         * (tiered service titles only; empty otherwise). Default empty
         * (size-mismatch only checked when non-empty).
         */
        val laurelPriorRanks: List<List<PriorRank>> = emptyList(),
    ) {
        /** Defensive copies — R8 invariant. */
        val laurelsCopy: List<String> = laurels.toList()
        val laurelCitationsCopy: List<String> = laurelCitations.toList()
        val laurelColorsCopy: List<String> = laurelColors.toList()
        val laurelConferredAtCopy: List<Long?> = laurelConferredAt.toList()
        val statLinesCopy: List<String> = statLines.toList()
        val laurelPriorRanksCopy: List<List<PriorRank>> = laurelPriorRanks.map { it.toList() }

        init {
            require(name.isNotEmpty()) { "DAC name must be non-empty" }
            require(hours.isFinite()) { "DAC hours must be finite (got $hours)" }
            require(hours >= 0.0) { "DAC hours must be non-negative (got $hours)" }
            require(laurelCitations.isEmpty() || laurelCitations.size == laurels.size) {
                "DAC laurelCitations must match laurels in length (got ${laurelCitations.size} vs ${laurels.size})"
            }
            require(laurelColors.isEmpty() || laurelColors.size == laurels.size) {
                "DAC laurelColors must match laurels in length (got ${laurelColors.size} vs ${laurels.size})"
            }
            require(laurelConferredAt.isEmpty() || laurelConferredAt.size == laurels.size) {
                "DAC laurelConferredAt must match laurels in length (got ${laurelConferredAt.size} vs ${laurels.size})"
            }
            require(laurelPriorRanks.isEmpty() || laurelPriorRanks.size == laurels.size) {
                "DAC laurelPriorRanks must match laurels in length (got ${laurelPriorRanks.size} vs ${laurels.size})"
            }
        }
    }

    companion object {
        /** R9 — max name length in Unicode codepoints (NOT UTF-16 code units). */
        const val MAX_NAME_CODEPOINTS: Int = 24
    }
}
