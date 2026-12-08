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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.FieldOutcomeMatch
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxScreenClass

/**
 * Field-comparison row.
 *
 * Specializes [AssayReveal]'s dense `AssayRowStatic` register but is a
 * distinct component — this row carries an interactive accept/reject
 * consent gesture ([VoxCheckbox]), which `AssayRowStatic`'s
 * `registry.B2a` whole-row-tap idiom explicitly does not (that idiom is
 * "non-destructive-only" per its own registry entry; a file-overwrite
 * consent gesture needs the real touch-target discipline).
 *
 * **Per-bucket layout switch (registry.L4).**
 * `Compact` renders a stacked [Column] (label caption → current value
 * full-width → "→ proposed" full-width → the toggle in its own trailing
 * row, so the 48dp floor never competes with the value text for width).
 * `Regular`/`Large` render a single inline [Row].
 *
 * **Overflow — never silent truncation.** Both layouts default to a
 * single-line, ellipsized value; tapping an ellipsized value expands it to
 * full text (unbounded lines) in place. A marquee was considered and
 * rejected here — this row already carries an interactive touch target
 * (the toggle) immediately adjacent to the value text, and an
 * auto-scrolling value under a static touch target reads as visually
 * unstable in a list of consent gestures; tap-to-expand keeps the row
 * static until the user asks for more.
 *
 * @param currentValue the file's own current value, `null`/blank renders "—".
 * @param proposedValue what was found; `null` renders "—" (should not occur
 *   for an actionable row — [actionable] gates whether the toggle shows).
 * @param actionable false for a KEEP_MINE/NO_OP field (any field the
 *   classifier resolved to no actionable change — including DISC/TRACK on a
 *   non-confident match; those two carry a live MusicBrainz producer and DO render
 *   actionable when a confident position was fetched) — renders
 *   [EnrichmentReviewCopy.NOT_CHECKED] in place of the value/toggle, NEVER
 *   presented as available, UNLESS [matched] is true (below).
 * @param matched
 *   True when the classifier resolved
 *   [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome.MATCH]
 *   for this field (both non-blank, and the tag and fetched value agree under
 *   the comparison fold, ART compared raw) — an explicit
 *   positive confirmation the file ALREADY carries the fetched value, never
 *   folded into the generic "Not checked yet" (that copy is reserved for a
 *   genuine [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome.NO_DATA] —
 *   nothing was fetched to compare at all). Only meaningful when
 *   [actionable] is `false` (a MATCH field is never independently
 *   actionable — the classifier never adds it to `fills`/`conflicts`).
 * @param isConflict true renders [EnrichmentReviewCopy.CONFLICT_EXPLANATION]
 *   beneath the row and tints the proposed value [WarningAmber].
 * @param noMatchFound True when
 *   THIS FIELD's own comparison resolved
 *   [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome.NO_DATA]
 *   — a non-actionable, non-matched field genuinely CHECKED, just with no
 *   result, and renders that explicit state rather than
 *   [EnrichmentReviewCopy.NOT_CHECKED]. **A caller-computed, PER-FIELD flag** —
 *   this component takes it as a plain boolean and
 *   does not itself derive it from a song-level tier; both `EnrichmentVerdictDetailScreen.kt`'s
 *   `FieldRow` and `DiscogsVerdictDetailScreen.kt`'s `DiscogsFieldRow`
 *   compute it from the field's own classifier outcome
 *   (`outcome == NO_DATA`/`FieldOutcome.NO_DATA`), never from a whole-song
 *   SILENT/no-candidate-at-all reading (see [EnrichmentReviewCopy.NO_MATCH_FOUND_FIELD]'s own
 *   KDoc for the full rationale, including why this is NOT a regression for
 *   a SILENT-tier song). Default `false` preserves every existing call site
 *   (previews, screenshot tests).
 */
@Composable
fun EnrichmentFieldComparisonRow(
    field: EnrichmentField,
    currentValue: String?,
    proposedValue: String?,
    checked: Boolean,
    actionable: Boolean,
    isConflict: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    matched: Boolean = false,
    noMatchFound: Boolean = false,
    /** Edition-gating. When
     *  `false`, the row still renders fully [actionable] (the CONFLICT
     *  tint/caption stays visible — only the toggle is suppressed, never the
     *  whole row genericized away) but the checkbox renders disabled and
     *  ignores taps ([VoxCheckbox]'s own `enabled` contract). Default `true`
     *  preserves every existing call site. */
    enabled: Boolean = true,
    /** MATCH-vs-
     *  KEEP_MINE differentiation: overrides the [MatchedRow] caption below
     *  the value. Defaults to [EnrichmentReviewCopy.ALREADY_MATCHES],
     *  unchanged for every existing caller. */
    matchedCaption: String = EnrichmentReviewCopy.ALREADY_MATCHES,
    /** Overrides the "checked, nothing found online" caption. Defaults to
     *  [EnrichmentReviewCopy.NO_MATCH_FOUND_FIELD], unchanged. */
    noMatchMessage: String = EnrichmentReviewCopy.NO_MATCH_FOUND_FIELD,
    /** Overrides the CONFLICT disclosure caption — lets a caller supply its
     *  own voice (e.g. Discogs' own double-touch disclosure) instead
     *  of the AcoustID [EnrichmentReviewCopy.CONFLICT_EXPLANATION] default.
     *  Unchanged for every existing caller. */
    conflictExplanation: String = EnrichmentReviewCopy.CONFLICT_EXPLANATION,
    /**
     * `true` for an
     * [actionable], non-[isConflict], non-ART soft FILL field whose default
     * was suppressed OFF because its own candidate carries an UNRESOLVED
     * hard-key conflict ([EnrichmentReviewViewModel.defaultFieldAcceptState][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.defaultFieldAcceptState]'s
     * own `identitySuspect` gate).
     * Without this, the
     * field renders unchecked with NO caption — indistinguishable from a
     * bug. Renders [EnrichmentReviewCopy.IDENTITY_SUSPECT_FILL_EXPLANATION]
     * beneath the row, same placement as [isConflict]'s own caption (the two
     * never co-occur — a CONFLICT field is never itself a suspect SOFT
     * fill). Default `false` preserves every existing call site; the Discogs
     * arm is structurally immune to this suppression (text-keyed, not fingerprint-
     * keyed) and never passes `true` here.
     */
    identitySuspectSoftFill: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxWidth().padding(vertical = voxDims.spacerXs)) {
        if (!actionable) {
            when {
                matched -> MatchedRow(field, currentValue, matchedCaption)
                // [noMatchFound] is caller-computed PER-FIELD — see this function's
                // own @param noMatchFound KDoc for the derivation
                // and why a SILENT-tier AcoustID song still renders this
                // branch (no regression) rather than NOT_CHECKED.
                noMatchFound -> NoMatchFoundRow(field, noMatchMessage)
                else -> NotCheckedRow(field)
            }
            return@Column
        }
        if (voxDims.screenClass == VoxScreenClass.Compact) {
            CompactFieldRow(field, currentValue, proposedValue, checked, isConflict, onToggle, enabled)
        } else {
            InlineFieldRow(field, currentValue, proposedValue, checked, isConflict, onToggle, enabled)
        }
        if (isConflict) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = conflictExplanation,
                style = MaterialTheme.typography.bodySmall,
                color = WarningAmber.copy(alpha = 0.85f),
            )
        } else if (field == EnrichmentField.ART) {
            // ART's own standing
            // disclosure. ART can never classify CONFLICT (see
            // EnrichmentReviewCopy.ART_REPLACE_EXPLANATION's own KDoc), so
            // this is an `else if`, not an additional `if` — the two never
            // co-occur, but this keeps the intent explicit rather than
            // relying on that invariant silently.
            //
            // This row already knows whether the file has existing art
            // (`currentValue` non-blank, threaded from
            // FieldComparison.existingFileValue): an art-LESS
            // track renders the honest "nothing is replaced" ADD copy; only
            // a track that already has a cover — an offered SWAP — renders
            // the "replaces" disclosure. Claiming a replace on an art-less
            // track would be dishonest confirm copy.
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (currentValue.isNullOrBlank()) {
                    EnrichmentReviewCopy.ART_ADD_EXPLANATION
                } else {
                    EnrichmentReviewCopy.ART_REPLACE_EXPLANATION
                },
                style = MaterialTheme.typography.bodySmall,
                color = WarningAmber.copy(alpha = 0.85f),
            )
        } else if (identitySuspectSoftFill) {
            // A suppressed
            // soft FILL field (see this row's own [identitySuspectSoftFill]
            // param KDoc). Muted (DimWhite), not WarningAmber — this is not
            // a destructive-action disclosure like the two captions above
            // (nothing overwrites), it explains why an ordinary fillable
            // field started unchecked.
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = EnrichmentReviewCopy.IDENTITY_SUSPECT_FILL_EXPLANATION,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.85f),
            )
        }
    }
}

/**
 * The detail screen's
 * "Select all / Clear all" header, rendered as `item(key = "select-all-header")`
 * IMMEDIATELY ABOVE the [EnrichmentFieldComparisonRow] `items(...)` block it
 * governs. Both
 * legs (AcoustID's `EnrichmentVerdictDetailScreen`, Discogs'
 * `DiscogsVerdictDetailScreen`) share this ONE component rather than each
 * hand-rolling its own header — the [EnrichmentReviewViewModel.selectAll][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.selectAll]/
 * [DiscogsReviewViewModel.selectAll][com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.selectAll]
 * mechanism is already byte-identical across arms (mirrors [keepAsIs][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.keepAsIs]'s
 * own shared-shape precedent), so the affordance that drives it stays shared
 * too.
 *
 * **Alignment — deliberately mirrors [CompactFieldRow]/[InlineFieldRow]'s own
 * checkbox geometry, per bucket, rather than a single generic layout.** The
 * two buckets place their [VoxCheckbox] at OPPOSITE edges of the row
 * (`Compact`: leading, x=0, the checkbox is the first element of the row —
 * see [CompactFieldRow]'s own trailing toggle `Row`; `Regular`/`Large`: the
 * checkbox is the LAST element of an inline `Row`, flush against the row's
 * trailing edge, after a fixed [FIELD_LABEL_COLUMN_DP] leading label column —
 * see [InlineFieldRow]). This header reproduces the SAME leading-edge/
 * trailing-edge split so its own master [VoxCheckbox] lands in exactly the
 * column every row beneath it renders its own toggle in — a header sitting
 * OVER the toggle column, not a centered or bolted-on strip.
 *
 * **Master checkbox IS the "Select all" affordance** (paired with a "Clear
 * all" control). `checked = allSelected` (every actionable field already on);
 * tapping it while unchecked calls [onSelectAll], tapping it while checked
 * calls [onClearAll] — a single control that reads its own current state
 * (satisfied/checked when everything is already on) rather than a dead
 * always-tappable button. The neighboring "Clear all" [TextButton] stays
 * independently reachable (never disabled) so a listener mid-way through
 * hand-toggling fields — not fully on, not fully off — can still reset in
 * one tap without first fighting the master checkbox to an "all on" state.
 *
 * **Suppressed entirely for an empty actionable set** — a NO_MATCH/
 * no-candidate row (e.g. Discogs' own no-match detail) has nothing to select,
 * so the header must NOT render for a row with empty actionableFields. Both call sites gate
 * this composable itself behind `actionableFields.isNotEmpty()` rather than
 * rendering a disabled/empty header — this component does not re-derive that
 * emptiness itself (no `EnrichmentCandidate`/`DiscogsReviewCandidate`
 * dependency here, keeping this component source-agnostic, same posture
 * [EnrichmentFieldComparisonRow] itself already takes).
 *
 * **[enabled] gate (pre-pick lock).** On the Discogs leg, a multi-candidate, not-yet-picked row renders
 * every [DiscogsFieldRow][com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsVerdictDetailScreen]
 * with its own toggle disabled (`toggleEnabled = !needsPick`) until an
 * edition is picked. Without a matching gate the header's
 * master checkbox/"Clear all" would stay live and could arm rank-0's fields
 * through the side door the field rows themselves lock. The Discogs call
 * site passes the SAME `toggleEnabled` its field rows use; the AcoustID
 * leg's rows are never edition-gated, so it passes the default `true`.
 *
 * **Label rides adjacent to the master checkbox, not the far-left field-label column.**
 * Placing [selectAllLabel] in the SAME fixed
 * [FIELD_LABEL_COLUMN_DP] leading column [InlineFieldRow] uses for its own
 * per-field caption would visually orphan the label from the control it
 * describes (the master checkbox sits at the far trailing edge, a whole row
 * away). The label therefore sits IMMEDIATELY before the trailing checkbox
 * — `Row[ "Clear all" TextButton --weight(1f)-- "Select all" label,
 * checkbox ]` — reading as one intentional header-over-the-toggle-column
 * unit rather than a bolted-on strip, while the checkbox itself STAYS flush
 * at the row's trailing edge, the exact x-position [InlineFieldRow]'s own
 * trailing [VoxCheckbox] lands at. `Compact` has the label adjacent to its
 * (leading) checkbox.
 *
 * **Weighting contract — the "Select all"
 * label is the SOLE shrink element on BOTH buckets; the master [VoxCheckbox]
 * and the "Clear all" [TextButton] are always UNWEIGHTED (natural/fixed
 * width).** Compose measures unweighted children first, so the checkbox and
 * button always get their space; the label — carrying the row's only
 * `weight(1f)` + `maxLines = 1` + [TextOverflow.Ellipsis] — absorbs whatever
 * remains and ellipsizes under pressure. This matters because the checkbox
 * is ALIGNMENT-LOAD-BEARING (it must land in the exact column every
 * [EnrichmentFieldComparisonRow] beneath it renders its own toggle in, per
 * this KDoc's own alignment section above) — it can never be the starved
 * child. A decorative `Spacer(weight(1f))` would compete with
 * the label for the row's slack, so there is none (nothing in this row is
 * ever purely decorative flex) and the label owns the weight outright.
 *
 * **Compact overflow-safe at large
 * font scale.** At font scale 1.5–2.0 on a Compact-Short (~320dp) device the
 * checkbox + label + "Clear all" [TextButton] would clip/overflow off the
 * row if a fixed [Spacer] `weight(1f)` sat between label and button (the label would
 * grow unbounded and shove the button past the trailing edge), or if the label carried
 * `weight(1f, fill = false)` alongside a decorative Spacer (the
 * two would compete for slack and the fixed-size checkbox could be
 * starved past the row's trailing edge at the Regular-bucket floor).
 * The weighting contract above (label is the SOLE `weight(1f)`, no Spacer)
 * is the correct shape: the label shrinks and ellipsizes to whatever room
 * remains, and the checkbox/"Clear all" (also `maxLines = 1`/ellipsized)
 * always stay on-row, fully sized.
 *
 * **Vertical rhythm — deliberately [LocalVoxDimensions.spacerXs] on BOTH
 * buckets, not [CompactFieldRow]'s own `spacerXxs`.** This header has no
 * label/value stack above its single row the way [CompactFieldRow] does (the
 * `spacerXxs` there separates that stack from ITS toggle row); this
 * component's own single Row is the direct sibling of
 * [EnrichmentFieldComparisonRow]'s outer `Column`, which pads itself with
 * `spacerXs` — the header matches THAT token, not `CompactFieldRow`'s
 * internal sub-spacing, so it reads at the same rhythm as every field row
 * beneath it, Compact included.
 */
@Composable
fun SelectAllClearAllHeaderRow(
    allSelected: Boolean,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier,
    /** `false`
     *  disables the master checkbox AND "Clear all" (mirrors
     *  [EnrichmentFieldComparisonRow]'s own `enabled` contract: disabled,
     *  ignores taps, [VoxCheckbox]'s own `enabled` gate). Default `true`
     *  preserves every existing call site (AcoustID, previews,
     *  screenshot tests). */
    enabled: Boolean = true,
    selectAllLabel: String = EnrichmentReviewCopy.SELECT_ALL_FIELDS_LABEL,
    clearAllLabel: String = EnrichmentReviewCopy.CLEAR_ALL_FIELDS_LABEL,
) {
    val voxDims = LocalVoxDimensions.current
    val checkbox = @Composable {
        VoxCheckbox(
            checked = allSelected,
            onCheckedChange = if (enabled) { { if (allSelected) onClearAll() else onSelectAll() } } else null,
            enabled = enabled,
            modifier = Modifier.semanticsContentDescription(selectAllLabel),
        )
    }
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (voxDims.screenClass == VoxScreenClass.Compact) {
            // Mirrors CompactFieldRow's own toggle Row — the checkbox is the
            // FIRST element, leading edge, x=0, UNWEIGHTED (fixed/natural
            // width, load-bearing per the weighting contract above). The
            // label carries the ONLY weight(1f) + single-line ellipsis, so
            // it — not the checkbox or "Clear all" — is what shrinks under
            // pressure at large font scale.
            checkbox()
            Text(
                text = selectAllLabel,
                style = MaterialTheme.typography.labelMedium,
                color = WarmWhiteAccent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = voxDims.spacerXs),
            )
            TextButton(onClick = onClearAll, enabled = enabled) {
                Text(
                    text = clearAllLabel,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            // "Select all" rides adjacent to the
            // master checkbox (this Text immediately precedes it, both
            // trailing) instead of sitting in InlineFieldRow's own
            // FIELD_LABEL_COLUMN_DP leading label column; the checkbox
            // itself is untouched — still the row's last element, flush at
            // the trailing edge, the exact column InlineFieldRow's own
            // trailing VoxCheckbox lands in. The label carries the SOLE
            // weight(1f) — "Clear all" and the
            // checkbox are both measured first at their natural/fixed width
            // and can never be starved; the label absorbs all remaining
            // slack and ellipsizes.
            TextButton(onClick = onClearAll, enabled = enabled) {
                Text(
                    text = clearAllLabel,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = selectAllLabel,
                style = MaterialTheme.typography.labelMedium,
                color = WarmWhiteAccent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = voxDims.spacerXs),
            )
            checkbox()
        }
    }
}

/** The explicit MATCH row: the file already
 *  carries the fetched value, shown as an honest positive confirmation
 *  ([FieldOutcomeMatch] tint) instead of [EnrichmentReviewCopy.NOT_CHECKED].
 *  [currentValue] is shown (not "→ proposed", since there is no proposal —
 *  both sides already agree). */
@Composable
private fun MatchedRow(field: EnrichmentField, currentValue: String?, caption: String = EnrichmentReviewCopy.ALREADY_MATCHES) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = EnrichmentReviewCopy.fieldLabel(field),
            style = MaterialTheme.typography.labelMedium,
            color = DimWhite,
            modifier = Modifier.width(FIELD_LABEL_COLUMN_DP),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = artAwareCurrent(field, currentValue),
                style = MaterialTheme.typography.bodyMedium,
                color = FieldOutcomeMatch,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = FieldOutcomeMatch.copy(alpha = 0.85f),
            )
        }
    }
    Spacer(modifier = Modifier.height(voxDims.spacerXxs))
}

@Composable
private fun NotCheckedRow(field: EnrichmentField) =
    PlainStatusRow(field, EnrichmentReviewCopy.NOT_CHECKED)

/** **Field defect 3** — the "checked, nothing found online" state, distinct
 *  from [NotCheckedRow]'s genuine pre-check state (see this row's caller's
 *  own `noMatchFound` KDoc). */
@Composable
private fun NoMatchFoundRow(field: EnrichmentField, message: String = EnrichmentReviewCopy.NO_MATCH_FOUND_FIELD) =
    PlainStatusRow(field, message)

@Composable
private fun PlainStatusRow(field: EnrichmentField, message: String) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = EnrichmentReviewCopy.fieldLabel(field),
            style = MaterialTheme.typography.labelMedium,
            color = LocalTextContrastColors.current.lead,
            modifier = Modifier.width(FIELD_LABEL_COLUMN_DP),
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = LocalTextContrastColors.current.tertiary,
            modifier = Modifier.weight(1f),
        )
    }
    Spacer(modifier = Modifier.height(voxDims.spacerXxs))
}

@Composable
private fun CompactFieldRow(
    field: EnrichmentField,
    currentValue: String?,
    proposedValue: String?,
    checked: Boolean,
    isConflict: Boolean,
    onToggle: () -> Unit,
    enabled: Boolean = true,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = EnrichmentReviewCopy.fieldLabel(field),
            style = MaterialTheme.typography.labelMedium,
            color = DimWhite,
        )
        ExpandableValue(text = artAwareCurrent(field, currentValue), color = DimWhite)
        ExpandableValue(
            text = artAwareProposed(field, proposedValue),
            color = if (isConflict) WarningAmber else WarmWhiteAccent,
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = voxDims.spacerXxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VoxCheckbox(
                checked = checked,
                onCheckedChange = if (enabled) { { onToggle() } } else null,
                enabled = enabled,
                modifier = Modifier.semanticsContentDescription(
                    EnrichmentReviewCopy.toggleContentDescription(field, checked),
                ),
            )
            Text(
                text = if (checked) "Will apply" else "Will keep yours",
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite,
            )
        }
    }
}

@Composable
private fun InlineFieldRow(
    field: EnrichmentField,
    currentValue: String?,
    proposedValue: String?,
    checked: Boolean,
    isConflict: Boolean,
    onToggle: () -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = EnrichmentReviewCopy.fieldLabel(field),
            style = MaterialTheme.typography.labelMedium,
            color = DimWhite,
            modifier = Modifier.width(FIELD_LABEL_COLUMN_DP),
        )
        Column(modifier = Modifier.weight(1f)) {
            ExpandableValue(text = artAwareCurrent(field, currentValue), color = DimWhite)
            ExpandableValue(
                text = artAwareProposed(field, proposedValue),
                color = if (isConflict) WarningAmber else WarmWhiteAccent,
            )
        }
        VoxCheckbox(
            checked = checked,
            onCheckedChange = if (enabled) { { onToggle() } } else null,
            enabled = enabled,
            modifier = Modifier.semanticsContentDescription(
                EnrichmentReviewCopy.toggleContentDescription(field, checked),
            ),
        )
    }
}

/** Tap-to-expand single value line — collapsed = 1 line + ellipsis, expanded
 *  = unbounded lines. Never silently truncates (C2). */
@Composable
private fun ExpandableValue(text: String, color: Color) {
    // rememberSaveable so the expand/collapse
    // state survives a config change (rotation, dark/light system flip).
    var expanded by rememberSaveable(text) { mutableStateOf(false) }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        maxLines = if (expanded) Int.MAX_VALUE else 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clickable { expanded = !expanded },
    )
}

private fun String?.orDash(): String = this?.takeIf { it.isNotBlank() } ?: "—"

/** The proposed-value display. For ART, [proposedValue] is a LOCAL cache
 *  file path — never show that raw path to a
 *  listener; the cover preview tile already shows the image, so the row just
 *  names the change. Every other field shows its fetched text value. */
private fun artAwareProposed(field: EnrichmentField, proposedValue: String?): String =
    if (field == EnrichmentField.ART) "→ New cover art" else "→ ${proposedValue.orDash()}"

/**
 * **The CURRENT-value counterpart to [artAwareProposed].**
 * The art comparison builder
 * ([com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons])
 * now populates ART's [FieldComparison.existingFileValue][com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison.existingFileValue]
 * with the song's own real `embeddedArtPath ?: albumArtUri` cache/content
 * path — the SAME raw-path leak [artAwareProposed] already guards on the
 * proposed side. Renders "Your cover" (the cover preview tile above this row
 * already shows the actual image) whenever [currentValue] is non-blank;
 * blank renders the ordinary "—" via [orDash]. Every other field is
 * unaffected — its raw current value still renders verbatim.
 */
private fun artAwareCurrent(field: EnrichmentField, currentValue: String?): String =
    if (field == EnrichmentField.ART) {
        if (currentValue.isNullOrBlank()) "—" else "Your cover"
    } else {
        currentValue.orDash()
    }

/** Fixed label-column width for the inline (Regular/Large) layout — mirrors
 *  `AssayReveal`'s own `ASSAY_LABEL_COLUMN_DP` fixed-column idiom (a
 *  bucket-flat sub-bucket sentinel so the value column aligns down the
 *  table; the field labels here are short enough — "Album Artist" is the
 *  longest — that a slightly narrower column than the Assay's still holds). */
private val FIELD_LABEL_COLUMN_DP = 92.dp

private fun Modifier.semanticsContentDescription(description: String): Modifier =
    this.then(
        Modifier.semantics { contentDescription = description },
    )
