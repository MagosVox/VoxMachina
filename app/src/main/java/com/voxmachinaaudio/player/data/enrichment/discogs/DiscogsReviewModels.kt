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

import com.voxmachinaaudio.player.common.tagValuesAgree
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField

/**
 * Discogs review-queue read model.
 *
 * **Deliberately a SEPARATE, SMALLER model than
 * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate]/
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier] —
 * a scoping decision, not an oversight.** AcoustID's own review pipeline
 * carries a four-tier verdict classifier (Attested/Surmised/Contested/
 * Silent), FILL-vs-CONFLICT per-field toggles, a multi-edition picker, and
 * an ART carrier leg — machinery earned by AcoustID's OWN ambiguity (a
 * fingerprint match can be wrong; a hard-key conflict is a real signal
 * something may have matched incorrectly). Discogs' match engine
 * ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine])
 * already surfaces its own confidence signal (`relevance`/`isExactMatch`)
 * rather than a server score, and the default write policy is
 * FILL-EMPTY-ONLY — the "never silently overwrite a witnessed field"
 * boundary (bounded_egress_paths.md Path V, "Fidelity-truth boundary") is satisfied by never writing a field the listener's own tags
 * already carry a value for. A differing field is only ever overwritten by an
 * explicit, listener-ratified per-field opt-in (see
 * [DiscogsReviewCandidate.conflictFields]).
 *
 * **Field scope — ALBUM / ALBUM_ARTIST / YEAR / LABEL / CATALOG_NUMBER /
 * GENRE (release-level, ALWAYS offered) plus TITLE / ARTIST / TRACK / DISC
 * (track-level, offered ONLY on a confident track match — see "Track-level
 * fields" below), plus RELEASE_DATE / STYLE / COUNTRY / BARCODE / MEDIA /
 * COMPOSER / PRODUCER / ENGINEER / MIXER (ALWAYS offered), the SAME
 * [EnrichmentField] enum AcoustID writes** (never a parallel field taxonomy —
 * this is what makes
 * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]'s
 * existing field-selective revert already source-agnostic, zero new revert
 * code). Every field reads back a real [SongEntity] column, so none is
 * blind-write. `country` and `styles` are also kept as informational display
 * strings ([DiscogsReviewCandidate.country]/[DiscogsReviewCandidate.styles])
 * alongside their comparison rows; [DiscogsCandidateEntity.country]/
 * [DiscogsCandidateEntity.styles] are the same storage columns.
 *
 * GENRE and STYLE are DELIBERATELY NEVER merged (Discogs' own genre/style
 * taxonomy distinction, preserved) — see "Genre/style tag-mapping decision"
 * below.
 *
 * **Track-level fields (TITLE/ARTIST/TRACK/DISC) — the FIDELITY GUARDRAIL:
 * write track#/disc#/title/artist ONLY on a confident match (exact title OR
 * unambiguous single position); low-confidence -> leave empty. A wrong track
 * number is worse than a missing one.** Matching a
 * song to its own row within a release's `tracklist[]` happens ONE layer
 * down ([DiscogsTrackMatcher], [DiscogsTrackPositionParser]) at
 * [DiscogsFetchStage.RESOLVE] time and is PERSISTED
 * ([DiscogsCandidateEntity.matchedTrackIsConfident]), never re-derived at
 * review/accept time — [discogsBuildFieldComparisons] below reads ONLY that
 * persisted boolean to decide whether to even CONSTRUCT the four track-level
 * comparisons at all (omitted entirely when `false`, not included with a
 * blank/low-confidence value).
 *
 * **Genre tag-mapping decision.**
 * Discogs returns `genre` as an
 * ARRAY (already comma-joined into
 * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity.genres]
 * at fetch time). The GENRE [EnrichmentField] tag value is every entry in
 * `genres[]`, joined with `", "` (comma-space, for a human-legible single
 * tag value — see [discogsGenreTagValue]) — Discogs' broader taxonomy maps
 * onto the file's own standard GENRE frame/key (ID3v2 `TCON`, Xiph `GENRE`,
 * APE `Genre`, MP4 `\251gen` — ALL standard tag-key mappings,
 * `taglib_native_bridge.cpp`'s own `KeyTableForField` KDoc). Discogs'
 * `styles[]` (a finer taxonomy than `genres[]`, e.g. "Ambient" under the
 * broader "Electronic" genre) is DELIBERATELY NEVER merged into the GENRE
 * value. STYLE is its OWN dedicated
 * [EnrichmentField] — [discogsStyleTagValue] is `styles[]`'s own
 * join function, semicolon-space, deliberately a DIFFERENT
 * separator from [discogsGenreTagValue]'s comma-space (the two never
 * conflate). [DiscogsReviewCandidate.styles] also stays an
 * informational display string.
 */
/**
 * SHAPE-mirror of [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome],
 * deliberately NOT that type: routing Discogs data through
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.classify]
 * is the fork trap — Discogs runs its own continuous-relevance comparison
 * model, no tier ladder. [FILL] and [CONFLICT] are the two outcomes ever
 * offered as a toggle; [MATCH] and [NO_DATA] are both inert display states
 * (Discogs already carries the value, or carries nothing at all).
 * Every comparison field reads a real [SongEntity] column, so
 * [CONFLICT]/[MATCH] are reachable across BOTH possible comparison-list
 * sizes (fifteen without a confident track match, nineteen with one —
 * see [discogsBuildFieldComparisons]'s own "fifteen or nineteen" KDoc).
 */
enum class DiscogsFieldOutcome { FILL, CONFLICT, KEEP_MINE, MATCH, NO_DATA }

data class DiscogsFieldComparison(
    val field: EnrichmentField,
    /** The song's LIVE current tag value — always re-read fresh by every
     *  caller that builds this comparison at accept time; never
     *  cached across a compose recomposition boundary for the WRITE
     *  decision (render-time comparisons may still be cached for display —
     *  see [DiscogsReviewViewModel][com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel]'s
     *  own class KDoc). Every field reads a real [SongEntity] column
     *  (COMPOSER wires into the existing shared row per that
     *  field's own KDoc), so `null` here means "the song's column is genuinely
     *  empty," not "structurally blind." [outcome] can resolve to
     *  [DiscogsFieldOutcome.CONFLICT]/[DiscogsFieldOutcome.MATCH] for every field. */
    val currentValue: String?,
    val fetchedValue: String?,
) {
    /** [DiscogsFieldOutcome] this comparison resolves to — the ONE
     *  classification both [isFillable] and [isConflict]
     *  derive from, so the two can never independently drift. Both values
     *  non-blank resolve to [DiscogsFieldOutcome.MATCH] when they agree under the
     *  comparison fold ([tagValuesAgree]: case, edge spaces and accents do not
     *  differ), otherwise [DiscogsFieldOutcome.CONFLICT]. */
    val outcome: DiscogsFieldOutcome
        get() = when {
            fetchedValue.isNullOrBlank() -> if (currentValue.isNullOrBlank()) DiscogsFieldOutcome.NO_DATA else DiscogsFieldOutcome.KEEP_MINE
            currentValue.isNullOrBlank() -> DiscogsFieldOutcome.FILL
            tagValuesAgree(currentValue, fetchedValue) -> DiscogsFieldOutcome.MATCH
            else -> DiscogsFieldOutcome.CONFLICT
        }

    /** FILL-EMPTY-ONLY (class KDoc) — actionable iff the live tag is blank
     *  AND Discogs offered a non-blank value
     *  (`currentValue.isNullOrBlank() && !fetchedValue.isNullOrBlank()`),
     *  derived through [outcome]. A non-blank [currentValue] that
     *  does not agree with [fetchedValue] (under the comparison fold) is
     *  [DiscogsFieldOutcome.CONFLICT], never
     *  [isFillable] — a conflict is only ever overwritten by an explicit per-field
     *  user act. */
    val isFillable: Boolean
        get() = outcome == DiscogsFieldOutcome.FILL

    /** **The data-layer half of the conflict classification.**
     *  `true` only for a field whose fetched value
     *  DIFFERS from a non-blank live tag. The per-field
     *  overwrite toggle/edition-gating render logic consumes this;
     *  this property is the pure classification alone — [DiscogsReviewCandidate.conflictFields]
     *  is the derived per-candidate set. */
    val isConflict: Boolean
        get() = outcome == DiscogsFieldOutcome.CONFLICT
}

/**
 * The ONE
 * hard-key-exclusion rule a bulk sweep's soft/hard split is ever computed
 * by — [DiscogsReviewCandidate.softConflictFields] (the render-time preview)
 * AND [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.performAccept]'s
 * own bulk dispatch fork BOTH call this, rather than each independently
 * re-writing `filterNot { it.isHardKey }`. Deliberately a plain [Set]
 * extension over an already-computed conflict-field set, NOT a shared
 * function that also sources the INPUT — [performAccept] still re-derives
 * its own `conflictFields` fresh, every dispatch, from THAT dispatch's own
 * live comparisons (TOCTOU, that function's own KDoc); only the
 * "which of these count as soft" RULE is shared, never the set it is
 * applied to.
 */
fun Set<EnrichmentField>.softOnly(): Set<EnrichmentField> = filterNotTo(mutableSetOf()) { it.isHardKey }

/** One reviewable Discogs candidate — the read (and re-derive-at-accept)
 *  unit. [comparisons] is always freshly computed against the [songId]'s
 *  LIVE tags and the SELECTED (or, absent a pick, top-scored) candidate —
 *  see [discogsBuildFieldComparisons]. */
data class DiscogsReviewCandidate(
    val songId: Long,
    val songTitle: String,
    val songArtist: String,
    val discogsReleaseId: Long,
    /** Discogs' own raw composite title (`"Artist - Album"`) — shown
     *  verbatim in the review UI as "what Discogs called it," distinct from
     *  the split [comparisons] values this candidate's ALBUM/ALBUM_ARTIST
     *  fields carry (class KDoc — split is a best-effort UI/apply
     *  convenience, not a guarantee). */
    val candidateTitle: String?,
    val comparisons: List<DiscogsFieldComparison>,
    /** [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity.relevance],
     *  surfaced verbatim so the review UI can show a match-quality signal
     *  before the listener ratifies. */
    val relevance: Double,
    /** Exact-vs-fuzzy flag —
     *  [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity.isExactMatch]. */
    val isExactMatch: Boolean,
    /** Informational-only context (class KDoc "Field scope") — never
     *  written, comma-joined display strings verbatim from
     *  [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity]. */
    val genres: String,
    val styles: String,
    val labels: String,
    val catalogNumber: String?,
    val country: String?,
    /**
     * **Full edition set — mirrors [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate.candidates]
     * exactly.** EVERY release candidate row [DiscogsCandidateDao.findBySongId]
     * returned for this song, rank-ascending — the full edition set
     * [com.voxmachinaaudio.player.ui.components.DiscogsEditionPicker]
     * renders. `emptyList()` only for direct-construction call
     * sites (previews/tests) that do not supply it.
     */
    val candidates: List<DiscogsCandidateEntity> = emptyList(),
    /**
     * **The LIVE [com.voxmachinaaudio.player.data.db.SongEntity]
     * this candidate was built against.** Carried (unlike AcoustID's
     * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate],
     * which patches only 4 FIXED release-scoped fields in place) because
     * Discogs' own comparison-field SET can structurally change size per
     * candidate — [DiscogsCandidateEntity.matchedTrackIsConfident] is
     * PER-CANDIDATE, so picking a different release can add or remove the
     * four track-level comparisons entirely, not just change their values.
     * [withCandidateSelection] therefore does a full re-derive via
     * [discogsBuildFieldComparisons] rather than an in-place field patch —
     * this is the value that re-derive reads. `null` only for direct-construction
     * call sites.
     */
    val song: SongEntity? = null,
) {
    /** The subset of [comparisons] this candidate can actually FILL right
     *  now — the review UI's own "N fields to fill" summary and the accept
     *  dispatch's own field-set source (re-derived fresh at accept time by
     *  the ViewModel, never trusted from a rendered snapshot). */
    val fillableFields: Set<EnrichmentField>
        get() = comparisons.filter { it.isFillable }.mapTo(mutableSetOf()) { it.field }

    /**
     * **The data-layer
     * conflict counterpart to [fillableFields].** Empty for a
     * candidate whose read-back fields all happen to be blank or
     * matching — non-empty only when a read-back field's fetched value
     * DIFFERS from a non-blank live tag ([DiscogsFieldComparison.isConflict]).
     *
     * [actionableFields] includes this set alongside [fillableFields];
     * [DiscogsReviewViewModel.defaultFieldAcceptState][com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.defaultFieldAcceptState]
     * derives its own FILL-on/CONFLICT-off default map off [actionableFields];
     * and [DiscogsReviewViewModel.performAccept][com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.performAccept]
     * dispatches a toggled-ON member of THIS set as a genuine overwrite.
     * A conflict field is never FORCE-enabled (it defaults OFF), but it
     * IS a reachable, listener-ratified, edition-gated opt-in.
     */
    val conflictFields: Set<EnrichmentField>
        get() = comparisons.filter { it.isConflict }.mapTo(mutableSetOf()) { it.field }

    /**
     * **The actionable set
     * a toggle/write path may ever consider: [fillableFields] ∪
     * [conflictFields].** Mirrors
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]'s
     * own companion `actionableFields(candidate)` hub function
     * (`(verdict.fills + verdict.conflicts).toSet()`) — the SAME "what could
     * ever be toggled" role. [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.defaultFieldAcceptState]
     * derives its FILL-on/CONFLICT-off default map off this set.
     */
    val actionableFields: Set<EnrichmentField>
        get() = fillableFields + conflictFields

    /**
     * **The ONE
     * `candidates.isNotEmpty()` derivation every no-match classification
     * site should key off**, rather than each independently re-spelling the
     * same raw list-emptiness check ([DiscogsReviewCopy.confidenceLabel]/
     * `confidenceColor`, [discogsConfidenceTier]'s own call sites in
     * [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewQueueScreen]/
     * [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsVerdictDetailScreen],
     * and [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.fillAll]'s
     * own tier filter). A no-match row's [candidates] list is genuinely
     * empty (terminal-no-candidate surfacing) — `false` here is
     * the single source of truth that classification reads.
     */
    val hasCandidates: Boolean
        get() = candidates.isNotEmpty()

    /**
     * **Discogs hard/soft split.**
     * The SOFT subset of
     * [conflictFields] (`!`[EnrichmentField.isHardKey]) a bulk Fill & Replace
     * sweep is permitted to overwrite. Does NOT touch [DiscogsFieldComparison.outcome]
     * — a pure partition of the
     * already-computed [conflictFields] set at the bulk-consumption site:
     * a blanket "exclude all conflictFields from bulk" would wrongly drop these too,
     * making Fill & Replace a button that does nothing beyond plain Fill.
     */
    val softConflictFields: Set<EnrichmentField>
        get() = conflictFields.softOnly()

    /**
     * The complementary hard-key subset of [conflictFields] — EXCLUDED from
     * any bulk sweep by construction. Reachable
     * ONLY per-file, where the detail screen's own current→proposed
     * comparison is the consented conflict a hard-key overwrite demands. A non-empty set
     * here is this candidate's own "left for per-file review" signal — the
     * queue row's per-file override marker
     * ([com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewQueueScreen]).
     */
    val hardKeyConflictFields: Set<EnrichmentField>
        get() = conflictFields.filterTo(mutableSetOf()) { it.isHardKey }

    /**
     * The field set a bulk sweep in [mode] would actually dispatch for this
     * candidate — [fillableFields] alone under [DiscogsApplyMode.FILL_ONLY];
     * [fillableFields] **plus** [softConflictFields] under
     * [DiscogsApplyMode.FILL_AND_REPLACE] (hard-key conflicts never included).
     * The function the queue screen's own count/manifest/
     * eligibility predicates read for the RENDER-TIME preview, so a
     * render-time "N fields" figure can never structurally drift from what
     * this same candidate's own soft/hard partition rule would dispatch
     * (mirrors the AcoustID sibling's own `rowHasDispatchableField`/
     * `tierManifestDispatchCounts` shared-predicate discipline).
     *
     * **[performAccept][com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.performAccept]
     * does NOT call this function.** The TOCTOU discipline
     * forbids it from trusting a render-time [DiscogsReviewCandidate] for
     * the WRITE at all — it re-derives its own fresh `comparisons`/
     * `conflictFields` inside the dispatch coroutine, then partitions THAT
     * fresh set via the SAME shared rule this function's own body uses
     * ([Set].[softOnly]) rather than re-implementing `filterNot { it.isHardKey }`
     * a second time. So the render-time preview (this function) and the
     * live dispatch (`performAccept`) share the PARTITION RULE, never a
     * shared render-time INPUT — the TOCTOU-safe shape (the rule the two apply
     * is identical; only the set each applies it to is independently,
     * freshly sourced).
     */
    fun bulkDispatchFields(mode: DiscogsApplyMode): Set<EnrichmentField> = when (mode) {
        DiscogsApplyMode.FILL_ONLY -> fillableFields
        DiscogsApplyMode.FILL_AND_REPLACE -> fillableFields + softConflictFields
    }
}

/**
 * **Discogs' own two-mode bulk apply
 * grammar ("arm-native affordances... Discogs-ONLY... Fill Only /
 * Fill & Replace").** AcoustID carries NO analog — identity is atomic
 * there, so it keeps its per-field selective, fill-only "Accept
 * match" flow; this enum has no sibling on that arm.
 *
 * [FILL_ONLY] (default — the default apply never overwrites)
 * never touches a differing field. [FILL_AND_REPLACE] is the explicit,
 * per-tier + per-file, confirmation-gated mode that
 * additionally overwrites [DiscogsReviewCandidate.softConflictFields] —
 * hard-key conflicts stay per-file by construction.
 */
enum class DiscogsApplyMode { FILL_ONLY, FILL_AND_REPLACE }

/** One row the Discogs review queue renders — mirrors
 *  [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow]'s
 *  own two-case shape (terminal vs. mid-pipeline), same "no fabricated
 *  placeholder" posture. */
sealed class DiscogsReviewRow {
    abstract val songId: Long

    data class Ready(val candidate: DiscogsReviewCandidate) : DiscogsReviewRow() {
        override val songId: Long get() = candidate.songId
    }
    data class Resolving(
        override val songId: Long,
        val songTitle: String,
        val songArtist: String,
        val stage: DiscogsFetchStage,
        /** Sort-mode plumbing, mirrors
         *  [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Resolving.album]/`albumArtist`
         *  so a still-resolving row also sorts correctly under
         *  [com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ALBUM]/`ALBUM_ARTIST`. */
        val album: String = "",
        val albumArtist: String? = null,
    ) : DiscogsReviewRow()
}

/**
 * **The Discogs twin of
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier],
 * scoped down to a three-way confidence band.** Discogs carries
 * no FILL/CONFLICT/CONTESTED/SILENT verdict ladder (class KDoc on
 * [DiscogsReviewCandidate], "Deliberately a SEPARATE, SMALLER model") — this
 * is NOT that ladder, only the SAME three confidence bands
 * [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.confidenceLabel]/
 * `confidenceColor` already surface per-row, also usable as a queue-wide
 * filter grouping ([discogsConfidenceTier]).
 *
 * **[NO_MATCH] is a fourth bucket, for NO_MATCH surfacing ONLY** — a
 * terminal (DONE/FAILED) row [DiscogsReviewRepository] surfaces with an
 * EMPTY candidate list, mirroring AcoustID's own
 * `EnrichmentVerdictTier.SILENT` bucket. This is NOT a
 * FILL/CONFLICT/CONTESTED/SILENT verdict ladder — no per-field
 * FILL/CONFLICT ladder is added, and the relevance-scoring concept is
 * unchanged; [NO_MATCH] answers a strictly narrower question ("did
 * Discogs return anything to score at all?"), orthogonal to the three
 * confidence bands EXACT/POSSIBLE/WEAK that partition candidates
 * that DID return.
 */
enum class DiscogsConfidenceTier { EXACT, POSSIBLE, WEAK, NO_MATCH }

/**
 * Derives a [DiscogsReviewCandidate]'s [DiscogsConfidenceTier] from
 * [relevance]/[isExactMatch] — the SAME thresholds
 * [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.confidenceLabel]/
 * `confidenceColor` key their own per-row pill on (`isExactMatch` first,
 * `relevance >= 0.6` second) — kept in lockstep deliberately, so a row's own
 * pill and its tier-chip bucket can never disagree on which band it falls
 * in.
 *
 * **[hasCandidates].** Defaults `true` so call sites that only ever have a
 * real primary candidate to score stay source-compatible. `false` (a
 * [DiscogsReviewCandidate] whose own
 * [DiscogsReviewCandidate.candidates] list is empty, a genuine no-match
 * row) short-circuits to [DiscogsConfidenceTier.NO_MATCH] BEFORE the
 * `isExactMatch`/`relevance` checks — a no-candidate row's [relevance] is a
 * fabricated `0.0` (class KDoc on [discogsBuildCandidate], "`0.0` when
 * `primary` is null"), never a genuine WEAK score, so it must never fall
 * through to the WEAK branch by coincidence.
 */
fun discogsConfidenceTier(relevance: Double, isExactMatch: Boolean, hasCandidates: Boolean = true): DiscogsConfidenceTier = when {
    !hasCandidates -> DiscogsConfidenceTier.NO_MATCH
    isExactMatch -> DiscogsConfidenceTier.EXACT
    relevance >= 0.6 -> DiscogsConfidenceTier.POSSIBLE
    else -> DiscogsConfidenceTier.WEAK
}

/**
 * **The Discogs twin of
 * [com.voxmachinaaudio.player.data.enrichment.review.sortReviewQueueRows].**
 * Reuses [com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode]
 * (the enum) and [com.voxmachinaaudio.player.data.enrichment.review.defaultReviewSortCollator]
 * VERBATIM (both source-agnostic) rather than
 * duplicating them; only the row-accessor SHAPE differs, since
 * [DiscogsReviewRow] is a structurally distinct sealed type from
 * [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow].
 * Same `compareBy(collator){...}` shape, same [discogsStatusOrder] twin
 * keyed off [DiscogsFetchStage.ordinal] instead of `EnrichmentStage.ordinal`.
 */
fun sortDiscogsReviewRows(
    rows: List<DiscogsReviewRow>,
    mode: com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode,
    collator: java.text.Collator = com.voxmachinaaudio.player.data.enrichment.review.defaultReviewSortCollator(),
): List<DiscogsReviewRow> = when (mode) {
    com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.TITLE -> rows.sortedWith(compareBy(collator) { discogsRowTitle(it) })
    com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ARTIST -> rows.sortedWith(compareBy(collator) { discogsRowArtist(it) })
    com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ALBUM -> rows.sortedWith(compareBy(collator) { discogsRowAlbum(it) })
    com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ALBUM_ARTIST -> rows.sortedWith(compareBy(collator) { discogsRowAlbumArtist(it) })
    com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.STATUS ->
        rows.sortedWith(compareBy<DiscogsReviewRow> { discogsStatusOrder(it) }.thenBy(collator) { discogsRowTitle(it) })
}

/** Pipeline-progress sort key — the Discogs twin of
 *  [com.voxmachinaaudio.player.data.enrichment.review.statusOrder],
 *  keyed off [DiscogsFetchStage.ordinal] (SEARCH < RESOLVE) instead of
 *  `EnrichmentStage.ordinal`. Discogs carries no verdict-TIER concept
 *  (relevance is a continuous score, not a tier enum — class KDoc
 *  "Deliberately a SEPARATE, SMALLER model"), so every [DiscogsReviewRow.Ready]
 *  row shares ONE post-pipeline bucket rather than AcoustID's per-tier
 *  sub-grouping; title (the secondary sort key) still orders within it. */
internal fun discogsStatusOrder(row: DiscogsReviewRow): Int = when (row) {
    is DiscogsReviewRow.Resolving -> row.stage.ordinal
    is DiscogsReviewRow.Ready -> DiscogsFetchStage.entries.size
}

/** `internal`, not `private` — reused by [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewQueueScreen]'s
 *  own [com.voxmachinaaudio.player.ui.components.FastScrollSidebar] wiring,
 *  mirroring [com.voxmachinaaudio.player.data.enrichment.review.rowTitle]'s
 *  own "reused by the letter-index, never re-derived divergently" role. */
internal fun discogsRowTitle(row: DiscogsReviewRow): String = when (row) {
    is DiscogsReviewRow.Ready -> row.candidate.songTitle
    is DiscogsReviewRow.Resolving -> row.songTitle
}

internal fun discogsRowArtist(row: DiscogsReviewRow): String = when (row) {
    is DiscogsReviewRow.Ready -> row.candidate.songArtist
    is DiscogsReviewRow.Resolving -> row.songArtist
}

internal fun discogsRowAlbum(row: DiscogsReviewRow): String = when (row) {
    is DiscogsReviewRow.Ready -> row.candidate.song?.album ?: ""
    is DiscogsReviewRow.Resolving -> row.album
}

/** Same blank-falls-back-to-artist idiom as
 *  [com.voxmachinaaudio.player.data.enrichment.review.rowAlbumArtist]. */
internal fun discogsRowAlbumArtist(row: DiscogsReviewRow): String = when (row) {
    is DiscogsReviewRow.Ready -> row.candidate.song?.albumArtist?.takeUnless { it.isBlank() } ?: row.candidate.songArtist
    is DiscogsReviewRow.Resolving -> row.albumArtist?.takeUnless { it.isBlank() } ?: row.songArtist
}

/**
 * Splits Discogs' own composite `"Artist - Album"` title into
 * `(artist, album)` — the ALBUM/ALBUM_ARTIST fill-candidate source (class
 * KDoc "Field scope"). Splits on the FIRST literal `" - "` occurrence
 * (Discogs' own documented release-title convention). An artist name that
 * itself contains " - " (rare) mis-splits — a KNOWN, accepted best-effort
 * limitation (an honest absence beats a fabricated split): both fields fall
 * back to `null` when [title] carries no `" - "` at all, rather than
 * guessing which half is which. `internal` for test visibility.
 */
internal fun splitDiscogsTitle(title: String?): Pair<String?, String?> {
    if (title.isNullOrBlank()) return null to null
    val separatorIndex = title.indexOf(" - ")
    if (separatorIndex < 0) return null to null
    val artist = title.substring(0, separatorIndex).trim().takeIf { it.isNotBlank() }
    val album = title.substring(separatorIndex + 3).trim().takeIf { it.isNotBlank() }
    return artist to album
}

/** The GENRE tag VALUE Discogs' own `genres[]` list maps to — every entry
 *  joined with `", "` (comma-space). See class KDoc "Genre/style
 *  tag-mapping decision" for the full rationale (never merges `styles[]`
 *  in). `internal` for test visibility. Blank/empty input yields `null` —
 *  an honest absence, never a fabricated empty-string tag value. */
internal fun discogsGenreTagValue(genresCommaJoined: String): String? =
    genresCommaJoined.split(",")
        .map(String::trim)
        .filter(String::isNotBlank)
        .takeIf { it.isNotEmpty() }
        ?.joinToString(", ")

/** The STYLE tag VALUE Discogs' own `styles[]` list maps to — [DiscogsCandidateEntity.styles]
 *  is stored comma-joined (same storage convention as [genres]),
 *  re-joined here with `"; "` (semicolon-space) — the
 *  permanent multi-value on-disk convention for STYLE and multi-name credit
 *  roles, deliberately DIFFERENT from [discogsGenreTagValue]'s own
 *  comma-space join (GENRE's join convention is not retrofitted).
 *  `internal` for test visibility. Blank/empty input
 *  yields `null` — an honest absence, never a fabricated empty-string tag
 *  value. */
internal fun discogsStyleTagValue(stylesCommaJoined: String): String? =
    stylesCommaJoined.split(",")
        .map(String::trim)
        .filter(String::isNotBlank)
        .takeIf { it.isNotEmpty() }
        ?.joinToString("; ")

/**
 * Builds [DiscogsFieldComparison]s for [song] against [candidate] — the ONE
 * function both the render-time read path AND the accept-time re-derive
 * path call, so the two can never structurally drift (the
 * re-derive is calling this function AGAIN with fresh arguments at
 * dispatch time, never a second, independently-written classification).
 *
 * **Fifteen or nineteen comparisons.** The release-level ALBUM/ALBUM_ARTIST/
 * YEAR/LABEL/CATALOG_NUMBER/GENRE are ALWAYS offered
 * (six); TITLE/ARTIST/TRACK/DISC are offered ONLY when [DiscogsCandidateEntity.matchedTrackIsConfident]
 * is `true` (ten) — the fidelity guardrail's own persisted verdict
 * ([DiscogsCandidateEntity]'s own class KDoc), never re-derived here. When
 * `false`, these four comparisons are OMITTED entirely (not included with a
 * blank fetched value) — low-confidence -> leave empty, enforced at the
 * comparison-construction boundary itself so no downstream reader could
 * accidentally surface a low-confidence guess. RELEASE_DATE/STYLE/COUNTRY/
 * BARCODE/MEDIA/COMPOSER/PRODUCER/ENGINEER/MIXER are ALWAYS appended
 * (nine more: fifteen or nineteen total).
 *
 * **Read-back.** All nine of those read back a real [SongEntity] column:
 * BARCODE/MEDIA/COMPOSER against [SongEntity.albumBarcode]/[SongEntity.albumMedia]/
 * [SongEntity.composer]; RELEASE_DATE/STYLE/COUNTRY/PRODUCER/ENGINEER/MIXER against
 * [SongEntity.releaseDate]/[SongEntity.style]/[SongEntity.country]/
 * [SongEntity.producer]/[SongEntity.engineer]/[SongEntity.mixer]. All nine
 * resolve [DiscogsFieldComparison.outcome] to
 * [DiscogsFieldOutcome.CONFLICT] / [DiscogsFieldOutcome.MATCH] / keep-mine,
 * not only FILL/NO_DATA. COMPOSER wires the Discogs `extraartists` source
 * into the EXISTING shared `EnrichmentField.COMPOSER` row — this is the ONLY
 * one of the nine that is not gated behind a fresh
 * [FieldRevertCodes][com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes]
 * code of its own. Every comparison gates its own
 * [DiscogsFieldComparison.isFillable] against a LIVE-CACHED [SongEntity]
 * column — never a stale render-time snapshot, at the
 * SAME call site every field shares.
 */
fun discogsBuildFieldComparisons(song: SongEntity, candidate: DiscogsCandidateEntity): List<DiscogsFieldComparison> {
    val (splitArtist, splitAlbum) = splitDiscogsTitle(candidate.title)
    val alwaysOffered = listOf(
        DiscogsFieldComparison(EnrichmentField.ALBUM, song.album.takeIf { it.isNotBlank() }, splitAlbum),
        DiscogsFieldComparison(EnrichmentField.ALBUM_ARTIST, song.albumArtist?.takeIf { it.isNotBlank() }, splitArtist),
        DiscogsFieldComparison(EnrichmentField.YEAR, song.releaseYear?.toString(), candidate.year),
        // The distinctive Discogs release fields: LABEL / CATALOG_NUMBER / GENRE.
        DiscogsFieldComparison(EnrichmentField.LABEL, song.recordLabel?.takeIf { it.isNotBlank() }, candidate.labels.split(",").map(String::trim).filter(String::isNotBlank).takeIf { it.isNotEmpty() }?.joinToString(", ")),
        DiscogsFieldComparison(EnrichmentField.CATALOG_NUMBER, song.albumCatalogNumber?.takeIf { it.isNotBlank() }, candidate.catalogNumber?.takeIf { it.isNotBlank() }),
        DiscogsFieldComparison(EnrichmentField.GENRE, song.genre?.takeIf { it.isNotBlank() }, discogsGenreTagValue(candidate.genres)),
        // RELEASE_DATE/STYLE/COUNTRY/PRODUCER/ENGINEER/MIXER read back their live
        // SongEntity columns, as do the BARCODE/MEDIA/COMPOSER rows below — all nine
        // resolve to real fill/conflict/match/keep-mine. RELEASE_DATE compares
        // against [SongEntity.releaseDate] (the String column), NOT
        // [SongEntity.releaseYear] — see that column's own KDoc for the disjoint-key
        // reasoning.
        DiscogsFieldComparison(EnrichmentField.RELEASE_DATE, song.releaseDate?.takeIf { it.isNotBlank() }, candidate.releaseDate?.takeIf { it.isNotBlank() }),
        DiscogsFieldComparison(EnrichmentField.STYLE, song.style?.takeIf { it.isNotBlank() }, discogsStyleTagValue(candidate.styles)),
        DiscogsFieldComparison(EnrichmentField.COUNTRY, song.country?.takeIf { it.isNotBlank() }, candidate.country?.takeIf { it.isNotBlank() }),
        // BARCODE/MEDIA/COMPOSER read back their live SongEntity columns (all three
        // populate at scan) — real fill/conflict/match/keep-mine. Mirrors
        // the LABEL/CATALOG_NUMBER/GENRE reads above.
        DiscogsFieldComparison(EnrichmentField.BARCODE, song.albumBarcode?.takeIf { it.isNotBlank() }, candidate.barcode?.takeIf { it.isNotBlank() }),
        DiscogsFieldComparison(EnrichmentField.MEDIA, song.albumMedia?.takeIf { it.isNotBlank() }, candidate.media?.takeIf { it.isNotBlank() }),
        DiscogsFieldComparison(EnrichmentField.COMPOSER, song.composer?.takeIf { it.isNotBlank() }, candidate.composer?.takeIf { it.isNotBlank() }),
        DiscogsFieldComparison(EnrichmentField.PRODUCER, song.producer?.takeIf { it.isNotBlank() }, candidate.producer?.takeIf { it.isNotBlank() }),
        DiscogsFieldComparison(EnrichmentField.ENGINEER, song.engineer?.takeIf { it.isNotBlank() }, candidate.engineer?.takeIf { it.isNotBlank() }),
        DiscogsFieldComparison(EnrichmentField.MIXER, song.mixer?.takeIf { it.isNotBlank() }, candidate.mixer?.takeIf { it.isNotBlank() }),
    )
    val trackFields = if (candidate.matchedTrackIsConfident) {
        listOf(
            DiscogsFieldComparison(EnrichmentField.TITLE, song.title.takeIf { it.isNotBlank() }, candidate.matchedTrackTitle?.takeIf { it.isNotBlank() }),
            DiscogsFieldComparison(EnrichmentField.ARTIST, song.artist.takeIf { it.isNotBlank() }, candidate.matchedTrackArtist?.split(",")?.map(String::trim)?.filter(String::isNotBlank)?.takeIf { it.isNotEmpty() }?.joinToString(", ")),
            DiscogsFieldComparison(EnrichmentField.TRACK, song.trackNumber?.toString(), candidate.matchedTrackNumber?.toString()),
            DiscogsFieldComparison(EnrichmentField.DISC, song.discNumber?.toString(), candidate.matchedTrackDiscNumber?.toString()),
        )
    } else {
        emptyList()
    }
    return alwaysOffered + trackFields
}

/**
 * Resolves the primary [DiscogsCandidateEntity] out of [candidates] — the
 * Discogs twin of [com.voxmachinaaudio.player.data.enrichment.review.selectedCandidate].
 * [selectedRank] non-null and matching some element's
 * [DiscogsCandidateEntity.rank] wins; otherwise falls back to the
 * relevance-first tie-break (`relevance DESC, rank ASC` — the SAME ordering
 * [DiscogsCandidateDao.findTopCandidate]'s own SQL and `performAccept`'s
 * local comparator both use) rather than
 * AcoustID's plain "lowest rank wins" fallback — Discogs' own candidates
 * carry a real derived confidence signal the AcoustID release list does
 * not, so the honest default is "most confident," not "first found."
 * `null` when [candidates] is empty.
 */
fun discogsSelectedCandidate(candidates: List<DiscogsCandidateEntity>, selectedRank: Int?): DiscogsCandidateEntity? {
    val byRank = selectedRank?.let { rank -> candidates.find { it.rank == rank } }
    return byRank ?: candidates.minWithOrNull(compareByDescending<DiscogsCandidateEntity> { it.relevance }.thenBy { it.rank })
}

/** Builds a [DiscogsReviewCandidate] for [song] against [candidates] — the
 *  full ranked candidate set. [selectedRank] resolves the primary candidate via
 *  [discogsSelectedCandidate]; `null` (no picker selection) gives the
 *  "most confident wins" reading. Mirrors
 *  [com.voxmachinaaudio.player.data.enrichment.review.buildCandidate]'s
 *  own "one function both read and accept call" shape. */
fun discogsBuildCandidate(song: SongEntity, candidates: List<DiscogsCandidateEntity>, selectedRank: Int? = null): DiscogsReviewCandidate {
    val primary = discogsSelectedCandidate(candidates, selectedRank)
    return DiscogsReviewCandidate(
        songId = song.id,
        songTitle = song.title,
        songArtist = song.artist,
        discogsReleaseId = primary?.discogsReleaseId ?: 0L,
        candidateTitle = primary?.title,
        comparisons = primary?.let { discogsBuildFieldComparisons(song, it) } ?: emptyList(),
        relevance = primary?.relevance ?: 0.0,
        isExactMatch = primary?.isExactMatch ?: false,
        genres = primary?.genres ?: "",
        styles = primary?.styles ?: "",
        labels = primary?.labels ?: "",
        catalogNumber = primary?.catalogNumber,
        country = primary?.country,
        candidates = candidates,
        song = song,
    )
}

/**
 * **Display-side re-derivation for the per-track
 * edition picker.** Mirrors [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate.withCandidateSelection]'s
 * OWN role (re-source what the row displays once a listener picks a
 * different edition) but takes a DIFFERENT shape: AcoustID's twin PATCHES
 * four fixed fields onto an already-built comparison list in place; this
 * function does a FULL re-derive via [discogsBuildFieldComparisons] instead
 * — see [DiscogsReviewCandidate.song]'s own KDoc for why (Discogs'
 * comparison-field SET can change size per candidate, `matchedTrackIsConfident`
 * being per-candidate; an in-place patch cannot add/remove list entries). A
 * no-op (`this`, unchanged) when [selectedRank] is `null`, [candidates] is
 * empty, or [song] is `null` (a direct-construction candidate —
 * the same defensive posture the AcoustID twin's own KDoc documents for its
 * `candidates.isEmpty()` case).
 */
fun DiscogsReviewCandidate.withCandidateSelection(selectedRank: Int?): DiscogsReviewCandidate {
    if (selectedRank == null || candidates.isEmpty() || song == null) return this
    val effective = discogsSelectedCandidate(candidates, selectedRank) ?: return this
    return copy(
        discogsReleaseId = effective.discogsReleaseId,
        candidateTitle = effective.title,
        comparisons = discogsBuildFieldComparisons(song, effective),
        relevance = effective.relevance,
        isExactMatch = effective.isExactMatch,
        genres = effective.genres,
        styles = effective.styles,
        labels = effective.labels,
        catalogNumber = effective.catalogNumber,
        country = effective.country,
    )
}
