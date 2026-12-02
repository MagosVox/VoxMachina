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

package com.voxmachinaaudio.player.ui.augury

/**
 * Sealed state for the Augury shelf section rendered below BitPerfectCard.
 *
 * State transitions:
 *  - [Loading] → initial state before the first count/materialization emission.
 *  - [Loading] → [SubThreshold] when whole_track count < 100.
 *  - [Loading] → [Shelves] when count ≥ 100 and at least one card is non-hidden.
 *  - [SubThreshold] → [Shelves] when the count crosses the threshold.
 *  - [Shelves] → [SubThreshold] is not expected in normal operation (counts are monotonically
 *    increasing under insert-only Sanctum doctrine), but the state machine is not
 *    artificially locked to prevent it (no invariant bars it).
 *
 * **Honest absence:** if all 8 cards are hidden below their pool floors AND
 * the threshold is met, the state machine emits [Shelves] with an empty list. The
 * render layer collapses both `SubThreshold` and `Shelves(emptyList())` to the same
 * [com.voxmachinaaudio.player.ui.augury.components.SubThresholdFooter] surface
 * — the "new rites unlock with time" message holds for any
 * device whose library hasn't yet produced a shelf, pre- or post-threshold. State
 * distinction preserved so the unlock-toast contract can fire on the first
 * non-empty Shelves emission rather than the count-crossing.
 */
public sealed interface AuguryShelfState {

    /** Initial state before data arrives. UI renders nothing additional beyond BitPerfectCard. */
    public data object Loading : AuguryShelfState

    /**
     * Whole-track count is below the 100-event threshold.
     *
     * UI renders [com.voxmachinaaudio.player.ui.augury.components.SubThresholdFooter]
     * below BitPerfectCard. No Augury cards render.
     *
     * @param count Current whole-track count. Used only for logging/debugging; UI does
     *   not display the raw count (no progress bar, no gamification).
     */
    public data class SubThreshold(val count: Int) : AuguryShelfState

    /**
     * Threshold met. One or more cards are ready for rendering.
     *
     * @param cards Ordered list of [AuguryCardRenderState] in materialization priority order
     *   (chunk_vibe first, the_genre_codex last). Hidden cards are **excluded** — this list
     *   contains only renderable cards. May be empty if all cards are below their pool floors.
     */
    public data class Shelves(val cards: List<AuguryCardRenderState>) : AuguryShelfState
}

/**
 * Render-ready state for a single Augury card.
 *
 * ALL string resolution — template variable substitution and dayKey-seeded pool selection —
 * is performed by the ViewModel before emission. The composable and detail screen consume
 * this directly; raw template tokens (`{Composer}`, `{Genre}`, `{VibeName}`,
 * `{anchorAlbumCount}`, `{ChunkLabel}`, `{SecondaryVibeName}`, `{TopFateCount}`,
 * `{TopAnchorDensity}`, `{ComposerPlays30d}`, `{LongestLapseDays}`, `{GenrePlays30d}`)
 * never reach the UI layer. The token set is 11 tokens; see [TemplateSubstitution] for rendering policy.
 *
  * The ViewModel
 * snapshots substitution-context values from the materialization row at render time.
 *
 * @param slug Card slug (from [com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs]).
 * @param dayKey The dayKey from the materialization source. Used for Save-as-manual date-stamp.
 * @param firstRenderDayKey The first dayKey on which this slug rendered non-hidden.
 *   Used to gate the 30-day teaching period for explanation selection.
 * @param title Resolved display title — pre-substituted by ViewModel. Fallback paths:
 *   - chunk_vibe: editorial vibe title from [RediscoveryAuguryCopy.VibeCatalog.titleForSlug];
 *     returns null (card hides) when vibeSlug is null OR slug is not in
 *     [RediscoveryAuguryCopy.VibeCatalog.titlesBySlug] — strict-null contract.
 *   - by_the_same_hand: "By the Same Hand: {Composer}" with composer substituted when
 *     non-null; falls back to static "By the Same Hand" when composer is null.
 *   - the_genre_codex: "The {Genre} Codex" with genre substituted when non-null;
 *     falls back to [RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_FALLBACK_TITLE]
 *     ("The Genre Codex") when genre is null.
 *   - other cards: fixed title strings from [RediscoveryAuguryCopy.Ceremonial].
 * @param subtitle Resolved dayKey-seeded subtitle — pre-substituted by ViewModel.
 *   Drawn from the appropriate card pool after filtering entries where substitution
 *   would fail (null-on-unresolved contract). Returns null
 *   (card hides) when all pool entries are unresolvable with the provided context.
 * @param explanation Resolved explanation prose — pre-substituted by ViewModel.
 *   Drawn from [RediscoveryAuguryCopy.CardExplanations] with 30-day teaching period
 *   applied. Template variables substituted via filter-then-select contract
 *   — pool filtered to
 *   substitution-clean entries before dayKey-seeded selection. Falls back to
 *   [RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK] when pool is empty or all
 *   entries are unresolvable.
 * @param closingLine Always [RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING].
 * @param trackCount Count of tracks in the materialized set.
 * @param songIds Ordered list of song IDs for this card's materialized set.
 * @param continuousAffordance When true, the materialized set is 100% uniform (bitDepth, sampleRate)
 *   and the continuous affordance text should render.
 * @param isStale When true, this card is rendering yesterday's materialization.
 *   UI shows [RediscoveryAuguryCopy.Ceremonial.STALE_BADGE_LABEL] via MarkerPill.
 * @param wagerModeBySongId Non-null only for the_forges_wager. Maps songId → "A"/"B" mode.
 */
public data class AuguryCardRenderState(
    val slug: String,
    val dayKey: String,
    val firstRenderDayKey: String?,
    val title: String,
    val subtitle: String,
    val explanation: String,
    val closingLine: String,
    val trackCount: Int,
    val songIds: List<Long>,
    val continuousAffordance: Boolean,
    val isStale: Boolean,
    val wagerModeBySongId: Map<String, String>?,
    // Schema-28 honest-context-snapshot fields.
    // Threaded through to TemplateSubstitution; downstream UI never reads these directly.
    val topFateCount: Int? = null,
    val topAnchorDensity: Int? = null,
    val composerPlays30d: Int? = null,
    val longestLapseDays: Int? = null,
    val genrePlays30d: Int? = null,
)
