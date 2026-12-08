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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdict
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.data.enrichment.review.withCandidateSelection
import com.voxmachinaaudio.player.ui.components.CogitatingDots
import com.voxmachinaaudio.player.ui.components.EnrichmentCoverArt
import com.voxmachinaaudio.player.ui.components.EnrichmentEditionPicker
import com.voxmachinaaudio.player.ui.components.LocalRegrantFolder
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.EnrichmentFieldComparisonRow
import com.voxmachinaaudio.player.ui.components.SelectAllClearAllHeaderRow
import com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings
import com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Verdict Detail (per-song review), spec §1.2.
 *
 * [VoxScreenHeader] (song identity, lux underline) + a column of
 * [EnrichmentFieldComparisonRow]s (one per [EnrichmentField]; a field never
 * fetched anything renders "not checked" or "checked, nothing found",
 * NEVER available) + a footer of the two
 * A6 actions: **"Retain Current"** (keep the file's existing values) and
 * **"Accept Replacement(s)"** (write the toggled-on fetched values), the
 * latter pluralized purely by the count of fields currently toggled on
 * ([EnrichmentReviewCopy.acceptLabel]) and disabled at zero. Both are a
 * single dispatch path ([onAcceptToggled]); see
 * [EnrichmentReviewViewModel.acceptToggledFields]'s own KDoc for why B1
 * forbids two code paths. The label is purely a
 * count derivation, never a second path.
 */
@Composable
fun EnrichmentVerdictDetailScreen(
    candidate: EnrichmentCandidate,
    fieldAcceptState: Map<EnrichmentField, Boolean>,
    writeState: WriteVisibleState,
    onToggleField: (EnrichmentField) -> Unit,
    onAcceptToggled: () -> Unit,
    onKeepAsIs: () -> Unit,
    onRetry: () -> Unit,
    /** [EnrichmentReviewViewModel.selectAll][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.selectAll]'s
     *  forward. No-op default so call sites that do not pass it (previews,
     *  screenshot tests) stay source-compatible. */
    onSelectAll: () -> Unit = {},
    /** [EnrichmentReviewViewModel.clearAll]'s forward, the header's own
     *  "Clear all" affordance. Deliberately DISTINCT from [onKeepAsIs] (the
     *  bottom "Retain Current" footer action, which still marks the song
     *  reviewed); "Clear all" only resets the toggle map. No-op default so
     *  call sites that do not pass it (previews, screenshot tests) stay
     *  source-compatible. */
    onClearAll: () -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** In the tablet-landscape two-pane layout the
     *  queue list is permanently visible beside this detail, so the back
     *  affordance is redundant (no back stack to pop). `false` omits the header
     *  back glyph (VoxScreenHeader's `onBack = null` root-destination pattern).
     *  Defaults `true`, so every portrait push-nav call-site is unchanged. */
    showBack: Boolean = true,
    /**
     * **The picker's own live pick for THIS
     * song**, threaded from
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.selectedCandidateRank].
     * `null` = no pick yet. Drives both the display-side re-derivation
     * ([withCandidateSelection]) and the disabled-Accept gate
     * ([EnrichmentReviewViewModel.requiresPick]). Defaults `null` so every
     * earlier call site (previews, screenshot tests) stays source-compatible.
     */
    selectedCandidateRank: Int? = null,
    /** The picker's own selection callback, forwarded to
     *  [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.setSelectedCandidate].
     *  No-op default for source compatibility with earlier callers. */
    onSelectCandidate: (Int) -> Unit = {},
    /** The song's OWN existing embedded art
     *  ([com.voxmachinaaudio.player.data.db.SongEntity.albumArtUri]),
     *  read into the review row distinct from the fetched candidate art.
     *  `null` renders the "before" tile as [VinylGroovePlaceholder] (no
     *  existing art), same fallback [SongItem][com.voxmachinaaudio.player.ui.components.SongItem]
     *  already uses. */
    existingAlbumArtUri: String? = null,
) {
    val voxDims = LocalVoxDimensions.current
    // The display-side re-derivation for whichever candidate is
    // currently picked (withCandidateSelection's own KDoc: a no-op when
    // selectedCandidateRank is null, the pre-picker rank-0 reading).
    val effectiveCandidate = remember(candidate, selectedCandidateRank) {
        candidate.withCandidateSelection(selectedCandidateRank)
    }
    val tierCopy = EnrichmentReviewCopy.tierCopy(candidate.verdict.tier)
    val fillsAndConflicts = EnrichmentReviewViewModel.actionableFields(effectiveCandidate)
    val needsPick = EnrichmentReviewViewModel.requiresPick(candidate, selectedCandidateRank)

    Column(modifier = modifier.fillMaxSize().background(MatteBlack)) {
        VoxScreenHeader(title = candidate.title.uppercase(), onBack = if (showBack) onBack else null)
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
            horizontalArrangement = Arrangement.Center,
        ) {
            // A long artist name must ellipsize rather than crowd or shove the
            // tier pill off-screen. `weight(1f, fill = false)` under
            // Arrangement.Center caps the name at the width the fixed-size pill
            // leaves, yet lets a short name report its intrinsic width so the
            // name+pill pair still centers as a group (the common case renders
            // unchanged). This is the bounded-text idiom (maxLines + ellipsis)
            // the queue rows use, ADAPTED for a Center-arranged pair — NOT bare
            // `weight(1f)`, which would stretch a short name and de-center the
            // pair.
            Text(
                candidate.artist,
                style = MaterialTheme.typography.bodyMedium,
                color = LocalTextContrastColors.current.lead,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
            MarkerPill(label = tierCopy.label, color = tierCopy.color)
        }
        // The tier MEANING (.cue), not
        // just the bare label, surfaces here too (spec §1.2's own header is
        // the natural second site alongside the queue row). The raw match
        // confidence is a SEPARATE line below ([EnrichmentReviewCopy.acoustIdMatchLine]),
        // rendered uniformly for every non-silent tier;
        // match confidence is orthogonal to the tier,
        // surfaced once and consistently, never folded into this cue.
        Text(
            tierCopy.cue,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
        )
        // Raw AcoustID match confidence (b).
        // Never rendered for SILENT (matchScore null there; the tier ladder
        // forces SILENT exactly when score is null, EnrichmentVerdictClassifier
        // step 1), so a plain null-gate is sufficient here.
        candidate.matchScore?.let { score ->
            Text(
                EnrichmentReviewCopy.acoustIdMatchLine(score),
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.tertiary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
            )
        }
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        when (writeState) {
            WriteVisibleState.Applied -> StatusLine(EnrichmentReviewCopy.APPLIED_LABEL, WarmWhiteAccent)
            is WriteVisibleState.AppliedWithNote -> StatusLine(writeState.message, WarmWhiteAccent)
            WriteVisibleState.InFlight -> CogitatingDots(
                label = EnrichmentReviewCopy.WRITING_LABEL,
                style = MaterialTheme.typography.labelMedium,
                color = LocalTextContrastColors.current.lead,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = LocalVoxDimensions.current.spacerXs),
            )
            is WriteVisibleState.RetryableFailure -> RetryStatusLine(writeState.message, onRetry)
            is WriteVisibleState.DoNotRetryFailure -> StatusLine(writeState.message, LocalTextContrastColors.current.lead)
            is WriteVisibleState.GrantReadOnly -> RetryStatusLine(writeState.message, LocalRegrantFolder.current, GrantedTreeStrings.CTA_ALLOW_WRITING)
            WriteVisibleState.Idle -> Unit
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding),
            verticalArrangement = Arrangement.spacedBy(voxDims.spacerXxs),
        ) {
            // The per-track edition picker + art-grid, ONE surface
            // (component KDoc). Only rendered for a genuinely multi-candidate
            // song (the `candidateCount > 1` gate); a single-candidate
            // row never has anything to pick and behaves as a plain row.
            if (candidate.verdict.candidateCount > 1) {
                item(key = "edition-picker") {
                    EnrichmentEditionPicker(
                        candidates = candidate.candidates,
                        selectedRank = selectedCandidateRank,
                        onSelect = onSelectCandidate,
                        modifier = Modifier.padding(vertical = voxDims.spacerSm),
                    )
                }
            }
            // The fetched cover-art preview, sealed
            // locally (zero view-time egress). As a LIST item (not a fixed
            // element above the list) it scrolls WITH the fields, so a short
            // landscape pane never has the art crowd the comparison rows
            // off-screen. A BEFORE/AFTER
            // pair, not the fetched art alone: [existingAlbumArtUri] (the
            // file's own current embedded art) beside [effectiveCandidate]'s
            // own [EnrichmentCandidate.artLocator] (the fetched/picked art).
            // The pair only makes sense when there IS
            // fetched art to compare; BeforeAfterArtRow collapses to a
            // single "Current" tile (its own KDoc) when artLocator is null,
            // rather than showing an empty "Found online" tile beside it.
            item(key = "cover-art") {
                BeforeAfterArtRow(
                    existingAlbumArtUri = existingAlbumArtUri,
                    fetchedArtLocator = effectiveCandidate.artLocator,
                    tileSize = voxDims.beforeAfterArtSize,
                )
            }
            // The "Select all / Clear all"
            // header, IMMEDIATELY ABOVE the field-comparison items() block it
            // governs (not in the bottom Retain/Accept action
            // bar, a different visual tier). Suppressed entirely for an
            // empty actionable set (SelectAllClearAllHeaderRow's own KDoc):
            // a candidate with no fills/conflicts/offered-ART has nothing to
            // select. "Clear all"
            // calls [onClearAll] ([EnrichmentReviewViewModel.clearAll]'s
            // forward), NOT [onKeepAsIs]: [onKeepAsIs] stamps
            // `reviewedAtMs` and drops the song from the review queue
            // (EnrichmentReviewRepository.markReviewed's own contract), so
            // wiring the header's local checkbox-reset control to it would be a
            // silent queue-eviction, not a reset. AcoustID's rows are always
            // interactive (no edition-pick gate), so `enabled` defaults `true`.
            if (fillsAndConflicts.isNotEmpty()) {
                item(key = "select-all-header") {
                    val allSelected = fillsAndConflicts.all { fieldAcceptState[it] == true }
                    SelectAllClearAllHeaderRow(
                        allSelected = allSelected,
                        onSelectAll = onSelectAll,
                        onClearAll = onClearAll,
                    )
                }
            }
            // Flat, ungrouped, enum-order list. An actionable-first section grouping
            // would cause a Large-bucket overflow and an "ALSO CHECKED" copy
            // contradiction.
            items(effectiveCandidate.comparisons, key = { it.field }) { comparison ->
                FieldRow(comparison, fillsAndConflicts, fieldAcceptState, effectiveCandidate.verdict, onToggleField)
            }
        }

        // The disabled-Accept explanation (a visible
        // reason, never a silent no-op) while a multi-candidate row has no
        // pick yet. See EnrichmentReviewViewModel.requiresPick's own KDoc:
        // the SAME predicate every accept/batch path already guards on.
        if (needsPick) {
            Text(
                EnrichmentReviewCopy.CHOOSE_EDITION_EXPLANATION,
                style = MaterialTheme.typography.labelMedium,
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXxs),
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
        ) {
            OutlinedButton(
                onClick = onKeepAsIs,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = SoftWhite),
            ) {
                // A single-line, non-wrapping label. The two
                // footer pills share one `weight(1f)` Row (equal WIDTH by
                // construction), but "Accept Replacements" is long enough to
                // wrap onto a second line at typical phone widths while this
                // shorter label never does; an unconstrained Text would let the
                // two buttons grow to different HEIGHTS despite matching
                // width. Both pills cap at one line, ellipsizing rather
                // than wrapping, so they stay a matched pair.
                Text(EnrichmentReviewCopy.KEEP_AS_IS_LABEL, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // Count-aware label: pluralized by how many fields
            // will actually be written (the toggled-on actionable fields). Same
            // dispatch call regardless (onAcceptToggled); see class KDoc.
            val replacementCount = fillsAndConflicts.count { fieldAcceptState[it] == true }
            Button(
                onClick = onAcceptToggled,
                // Disabled at zero OR while a multi-candidate
                // row has no pick (the UI half of the SAME
                // heresy gate the ViewModel already enforces unconditionally;
                // this disablement is the visible affordance, not the safety
                // boundary itself). The label pluralizes on replacementCount,
                // and must not read as a tappable action when nothing is
                // toggled on or nothing is picked yet.
                enabled = writeState != WriteVisibleState.InFlight && replacementCount > 0 && !needsPick,
                modifier = Modifier.weight(1f),
                // Never a stark white fill: a warm accent tint on the
                // dark ground, matching the sibling manifest dialog's
                // WarmWhiteAccent primary treatment.
                colors = ButtonDefaults.buttonColors(
                    containerColor = WarmWhiteAccent.copy(alpha = 0.14f),
                    contentColor = WarmWhiteAccent,
                    disabledContainerColor = DimWhite.copy(alpha = 0.06f),
                    disabledContentColor = DimWhite,
                ),
            ) {
                // Field defect 5 — see the "Retain Current" button's own
                // comment above; this is the label that actually wraps at
                // typical widths without this cap.
                Text(
                    EnrichmentReviewCopy.acceptLabel(replacementCount),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FieldRow(
    comparison: FieldComparison,
    actionableFields: Set<EnrichmentField>,
    toggleState: Map<EnrichmentField, Boolean>,
    verdict: EnrichmentVerdict,
    onToggleField: (EnrichmentField) -> Unit,
) {
    val actionable = comparison.field in actionableFields
    val isConflict = comparison.field in verdict.conflicts
    // The field's own classifier outcome, read
    // once and reused for BOTH the noMatchFound derivation and the KEEP_MINE
    // caption below, mirroring the Discogs arm's own `comparison.outcome`
    // single-source-of-truth shape (`DiscogsVerdictDetailScreen.kt`'s
    // `DiscogsFieldRow`).
    val outcome = EnrichmentVerdictClassifier.classifyField(comparison)
    EnrichmentFieldComparisonRow(
        field = comparison.field,
        currentValue = comparison.existingFileValue,
        proposedValue = comparison.fetchedValue,
        checked = toggleState[comparison.field] ?: false,
        actionable = actionable,
        isConflict = isConflict,
        onToggle = { onToggleField(comparison.field) },
        // MATCH renders as an explicit
        // confirmation, never folded into "Not checked yet". KEEP_MINE shares this SAME
        // branch (mirrors the Discogs arm's `outcome == MATCH || outcome ==
        // KEEP_MINE`, `DiscogsVerdictDetailScreen.kt:680`): a soft field
        // where the file's own value differs from a genuinely-fetched value
        // WAS checked and compared, so it must never fall to "Not checked
        // yet" (a lie). [matchedCaption] below distinguishes the two states.
        matched = comparison.field in verdict.matches || outcome == FieldOutcome.KEEP_MINE,
        matchedCaption = if (outcome == FieldOutcome.KEEP_MINE) {
            EnrichmentReviewCopy.KEEP_MINE_CAPTION
        } else {
            EnrichmentReviewCopy.ALREADY_MATCHES
        },
        // A PURE per-field derivation, no song-tier gate. Mirrors the Discogs
        // arm's own `outcome == DiscogsFieldOutcome.NO_DATA`
        // (`DiscogsVerdictDetailScreen.kt:681`) exactly. This screen is only
        // ever built for a candidate whose pipeline row has already reached
        // a terminal, classification-eligible state; a DONE-vs-FAILED
        // (SILENT-tier) terminal-state distinction is not built, and
        // the SAME per-field-only derivation the Discogs arm ships is the
        // non-regressing, honest baseline: a SILENT-tier song's fields (all
        // genuinely NO_DATA, since the RELEASE stage never ran) render
        // "Checked — nothing found online"; a KEEP_MINE/MATCH/FILL/
        // CONFLICT field is never also flagged noMatchFound (the `when` in
        // [EnrichmentVerdictClassifier.classifyField] is exhaustive and
        // mutually exclusive per comparison).
        noMatchFound = outcome == FieldOutcome.NO_DATA,
        // An actionable,
        // non-CONFLICT, non-ART field on a candidate that ALSO carries an
        // unresolved hard-key conflict is a suppressed soft FILL
        // (EnrichmentReviewViewModel.defaultFieldAcceptState's own
        // identitySuspect gate defaulted it off); caption it, don't leave
        // it reading as an unexplained bug.
        identitySuspectSoftFill = isIdentitySuspectSoftFill(comparison.field, actionable, isConflict, verdict),
    )
}

/**
 * Extracted (rather than left
 * inline in [FieldRow]) so it is directly unit-testable without a Compose
 * harness, mirroring [com.voxmachinaaudio.player.ui.screens.enrichment.queueRowNeedsIdentityResolution]'s
 * own extraction shape. `true` for an [actionable], non-[isConflict],
 * non-ART field whose candidate ALSO carries an unresolved hard-key
 * conflict ([verdict]`.conflicts.isNotEmpty()`); see
 * [com.voxmachinaaudio.player.ui.components.EnrichmentFieldComparisonRow]'s
 * own `identitySuspectSoftFill` param KDoc for the full
 * rationale. ART is excluded: it carries its OWN standing destructive
 * disclosure ([EnrichmentReviewCopy.ART_REPLACE_EXPLANATION] for a genuine
 * offered SWAP, [EnrichmentReviewCopy.ART_ADD_EXPLANATION] for an ordinary
 * art-less FILL) regardless of
 * identity-suspicion, and can never classify CONFLICT itself.
 */
internal fun isIdentitySuspectSoftFill(
    field: EnrichmentField,
    actionable: Boolean,
    isConflict: Boolean,
    verdict: EnrichmentVerdict,
): Boolean = actionable && !isConflict && field != EnrichmentField.ART && verdict.conflicts.isNotEmpty()

/**
 * **Before/after cover-art pair.** [existingAlbumArtUri] reuses `TrackArtThumbnail.kt:61-91`'s
 * own LOADING PATTERN (`AsyncImage` + [VinylGroovePlaceholder] fallback on
 * `onError`/absence), the PATTERN, not its literal 40dp size.
 * [fetchedArtLocator] reuses [EnrichmentCoverArt]
 * verbatim (already local-file-only). Both tiles share ONE size
 * token ([tileSize], [com.voxmachinaaudio.player.ui.util.VoxDimensions.beforeAfterArtSize])
 * and ONE corner radius ([BEFORE_AFTER_CORNER_RADIUS]) so they read as a
 * deliberate pair, not two independently-tuned
 * tiles.
 *
 * **No empty "Found online" tile when nothing was found.**
 * The before/after PAIR only makes sense when there is fetched art to
 * compare against; when [fetchedArtLocator] is null (no candidate art at
 * all: SILENT tier, or a match with no ART fill) this collapses to a
 * SINGLE [EnrichmentReviewCopy.CURRENT_ART_LABEL] tile rather than pairing
 * the file's real art beside an empty [EnrichmentReviewCopy.FOUND_ART_LABEL]
 * placeholder, which would read as "we looked and found a blank cover"
 * rather than "there was nothing to compare."
 */
@Composable
private fun BeforeAfterArtRow(
    existingAlbumArtUri: String?,
    fetchedArtLocator: String?,
    tileSize: androidx.compose.ui.unit.Dp,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerSm),
        horizontalArrangement = Arrangement.Center,
    ) {
        BeforeAfterTile(EnrichmentReviewCopy.CURRENT_ART_LABEL, tileSize) {
            var loadFailed by remember(existingAlbumArtUri) { mutableStateOf(false) }
            if (existingAlbumArtUri != null && !loadFailed) {
                AsyncImage(
                    model = existingAlbumArtUri,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    onError = { loadFailed = true },
                )
            } else {
                VinylGroovePlaceholder(
                    modifier = Modifier.fillMaxSize(),
                    cornerRadius = BEFORE_AFTER_CORNER_RADIUS.value,
                    intensity = 0.40f,
                )
            }
        }
        // Field defect 4 — only pair a "Found online" tile beside "Current"
        // when there is genuinely fetched art to show; otherwise the single
        // tile above is the whole row.
        if (fetchedArtLocator != null) {
            Spacer(modifier = Modifier.width(voxDims.spacerMd))
            BeforeAfterTile(EnrichmentReviewCopy.FOUND_ART_LABEL, tileSize) {
                EnrichmentCoverArt(
                    locator = fetchedArtLocator,
                    modifier = Modifier.fillMaxSize(),
                    cornerRadiusDp = BEFORE_AFTER_CORNER_RADIUS,
                )
            }
        }
    }
}

@Composable
private fun BeforeAfterTile(
    label: String,
    tileSize: androidx.compose.ui.unit.Dp,
    content: @Composable () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(tileSize)
                .clip(RoundedCornerShape(BEFORE_AFTER_CORNER_RADIUS))
                .background(MatteBlack),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXxs))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Shared corner radius for [BeforeAfterTile]'s two tiles, so the pair
 *  reads as harmonized (component KDoc above). */
private val BEFORE_AFTER_CORNER_RADIUS = 8.dp

@Composable
private fun StatusLine(text: String, color: Color) {
    val voxDims = LocalVoxDimensions.current
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
    )
}

@Composable
private fun RetryStatusLine(message: String, onRetry: () -> Unit, actionLabel: String = EnrichmentReviewCopy.RETRY_ACTION_LABEL) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, style = MaterialTheme.typography.labelMedium, color = SoftWhite, textAlign = TextAlign.Center)
        TextButton(onClick = onRetry, modifier = Modifier.minimumInteractiveComponentSize()) {
            Text(actionLabel, color = WarmWhiteAccent, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}
