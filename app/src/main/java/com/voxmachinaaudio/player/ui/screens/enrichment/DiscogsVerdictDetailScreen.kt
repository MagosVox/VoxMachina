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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFieldComparison
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFieldOutcome
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate
import com.voxmachinaaudio.player.data.enrichment.discogs.withCandidateSelection
import com.voxmachinaaudio.player.ui.components.CogitatingDots
import com.voxmachinaaudio.player.ui.components.DiscogsEditionPicker
import com.voxmachinaaudio.player.ui.components.EnrichmentFieldComparisonRow
import com.voxmachinaaudio.player.ui.components.LocalRegrantFolder
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.SelectAllClearAllHeaderRow
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.MismatchMarker
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * Discogs Verdict Detail (per-song review), full parity with the AcoustID
 * verdict detail.
 *
 * **Adapts [EnrichmentVerdictDetailScreen]'s own STRUCTURE** (named delta
 * below) as a **parallel file**, never a
 * generalized/parameterized shared screen: the SAME choice
 * [DiscogsReviewQueueScreen] already made against
 * [EnrichmentReviewQueueScreen]. [VoxScreenHeader] + a [LazyColumn] of
 * [EnrichmentFieldComparisonRow]s (REUSED VERBATIM, never reimplemented)
 * + per-field [com.voxmachinaaudio.player.ui.components.VoxCheckbox]
 * toggles (inside that reused row) + the [DiscogsEditionPicker] host + a
 * footer count-aware Accept / Retain pair.
 *
 * **Named delta from [EnrichmentVerdictDetailScreen]:**
 *  - **No cover-art leg at all**: art is never fetched through
 *    this pipeline; there is no before/after art row, no
 *    [com.voxmachinaaudio.player.ui.components.EnrichmentCoverArt] call
 *    anywhere in this file.
 *
 * [DiscogsFieldRow] reads
 * [DiscogsFieldComparison.outcome] directly and can render CONFLICT
 * (§2.7, the six pre-existing read-back fields only; the nine blind-write
 * fields structurally cannot, §15's own
 * "BLIND-WRITE BY DESIGN" policy), MATCH, and KEEP_MINE distinctly. See
 * [DiscogsFieldRow]'s own KDoc for the full shape (section grouping,
 * mismatch marker, edition-gating, marker↔conflict link).
 */
@Composable
fun DiscogsVerdictDetailScreen(
    candidate: DiscogsReviewCandidate,
    fieldAcceptState: Map<EnrichmentField, Boolean>,
    writeState: WriteVisibleState,
    onToggleField: (EnrichmentField) -> Unit,
    onAccept: () -> Unit,
    onKeepAsIs: () -> Unit,
    onRetry: () -> Unit,
    /** [DiscogsReviewViewModel.selectAll]'s
     *  forward, mirrors [EnrichmentVerdictDetailScreen]'s own `onSelectAll`
     *  param exactly. No-op default so call sites that do not pass it (previews,
     *  screenshot tests) stay source-compatible. */
    onSelectAll: () -> Unit = {},
    /** [DiscogsReviewViewModel.clearAll]'s forward, mirrors
     *  [EnrichmentVerdictDetailScreen]'s own `onClearAll` param exactly.
     *  Deliberately distinct from [onKeepAsIs] (the bottom "Retain Current"
     *  footer action, which stays local-only on this leg already). No-op
     *  default for source compatibility. */
    onClearAll: () -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** `MainActivity.kt`'s
     *  `DiscogsReviewPaneHost` wires `TwoPaneHost` for this exact screen.
     *  This single [showBack] param is what lets ONE screen serve BOTH
     *  postures without a parallel variant: `false` in the two-pane right
     *  pane (the adjacent list IS the back affordance, no stack to pop) and
     *  `true` in the pushed single-pane nav destination, mirroring
     *  [EnrichmentVerdictDetailScreen]'s own `showBack` param exactly.
     *  Defaults `true` for source compatibility with any call
     *  site that predates the two-pane host. */
    showBack: Boolean = true,
    /** Full-parity build — the picker's own live pick for THIS song,
     *  threaded from [DiscogsReviewViewModel.selectedCandidateRank]. `null`
     *  = no pick yet. Mirrors [EnrichmentVerdictDetailScreen]'s own
     *  `selectedCandidateRank` param exactly. */
    selectedCandidateRank: Int? = null,
    /** Full-parity build — the picker's own selection callback, forwarded
     *  to [DiscogsReviewViewModel.setSelectedCandidate]. */
    onSelectCandidate: (Int) -> Unit = {},
    /** **Consent gate on
     *  the Discogs image egress:** the live
     *  [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.discogsEgressConsentEnabled]
     *  value, threaded straight through to [DiscogsEditionPicker]'s own
     *  required gate. **NO default.** A
     *  `false` default would let a forgotten call site compile silently (still
     *  fail-closed, but silently); every caller must name this
     *  explicitly, so the compile-time safety holds at
     *  EVERY layer, not just the leaf [DiscogsRemoteThumbnail] gate. */
    discogsEgressConsentEnabled: Boolean,
    /** `true` when the listener has TOUCHED a field choice
     *  for this song ([DiscogsReviewViewModel.fieldAcceptState] has an entry,
     *  a fill or a deliberate conflict-overwrite toggle). When `true`, tapping
     *  a DIFFERENT edition raises the [RepickResetDialog] confirmation first,
     *  since §2.7b's ratified toggle-reset-on-repick would otherwise silently
     *  discard that choice. `false` (default, and the untouched common case)
     *  repicks with no friction. Defaults `false` for source compatibility
     *  with static previews (which never drive the confirm path). */
    hasTouchedFieldChoices: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    val uriHandler = LocalUriHandler.current
    // A repick that would discard
    // touched field choices is confirmed first. Holds the
    // pending target rank between the picker tap and the listener's answer.
    var pendingRepickRank by androidx.compose.runtime.remember(candidate.songId) {
        androidx.compose.runtime.mutableStateOf<Int?>(null)
    }
    // The No-Match tap-to-expand
    // info affordance's own local dialog state. Mirrors registry.B2's shipped
    // default-48dp IconButton(Icons.Outlined.Info) + AlertDialog idiom, whose
    // genuine precedent is EqControlHeader.kt's AutoEQ-profile info button.
    // AssayReveal.kt is registry.B2a (whole-row-tap via
    // Modifier.clickable, a decorative non-interactive Icon, never an
    // IconButton) and RenderPipelineCard.kt uses registry.B2 Exception 2 (an
    // 18dp shrunk IconButton for its dense inline data rows); neither is the
    // SAME idiom this affordance actually reuses. A NEW local flag here, no
    // shared composable, no consolidation of the existing instances.
    var showNoMatchInfoDialog by androidx.compose.runtime.remember(candidate.songId) {
        androidx.compose.runtime.mutableStateOf(false)
    }
    // Full-parity build — the display-side re-derivation for whichever
    // candidate is currently picked (withCandidateSelection's own KDoc: a
    // no-op when selectedCandidateRank is null, the pre-picker top-scored
    // reading).
    val effectiveCandidate = androidx.compose.runtime.remember(candidate, selectedCandidateRank) {
        candidate.withCandidateSelection(selectedCandidateRank)
    }
    val needsPick = DiscogsReviewViewModel.requiresPick(candidate, selectedCandidateRank)

    Column(modifier = modifier.fillMaxSize().background(MatteBlack)) {
        VoxScreenHeader(title = candidate.songTitle.uppercase(), onBack = if (showBack) onBack else null)
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A long artist name must ellipsize rather than crowd the pill.
            // `weight(1f, fill = false)` under Arrangement.Center caps the name
            // at the space the fixed pill leaves while a short name still
            // centers as a pair — the bounded maxLines+ellipsis idiom ADAPTED
            // for a Center-arranged pair (not bare `weight(1f)`). Mirrors
            // EnrichmentVerdictDetailScreen's own header row.
            Text(
                candidate.songArtist,
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
            // CL-INV-9 — the match-quality signal, same three-way distinct
            // color as the queue row's own pill.
            MarkerPill(
                // FC-6/FC-4 — a genuinely no-match song is tappable into this
                // detail screen too (the queue row's whole surface is a
                // drill-in), so this pill must key off the SAME hasCandidates
                // signal the queue row's own pill does, never defaulting a
                // no-candidate row into a fabricated "Weak match" read.
                label = DiscogsReviewCopy.confidenceLabel(candidate.relevance, candidate.isExactMatch, candidate.hasCandidates),
                color = DiscogsReviewCopy.confidenceColor(candidate.relevance, candidate.isExactMatch, candidate.hasCandidates),
            )
        }
        if (!effectiveCandidate.candidateTitle.isNullOrBlank()) {
            // This screen
            // has exactly ONE release in scope (effectiveCandidate), so its
            // own attribution is a tappable link to that release's own
            // Discogs page, not the bare homepage the queue's own top
            // banner uses (DiscogsReviewCopy.releaseUrl's own KDoc for
            // why the two screens differ).
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { uriHandler.openUri(DiscogsReviewCopy.releaseUrl(effectiveCandidate.discogsReleaseId)) }) {
                    Text(
                        "Discogs: ${effectiveCandidate.candidateTitle}",
                        style = MaterialTheme.typography.bodySmall,
                        color = WarmWhiteAccent,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // The actionable set (and therefore the footer's own
        // "N fields" count / Accept-enabled gate) widens to fillable ∪
        // conflict, mirroring DiscogsReviewViewModel.performAccept's own
        // widened dispatch set exactly; a toggled-ON conflict field
        // counts toward "Fill in N fields" too, not just a fillable one.
        //
        // [conflictAcceptedCount] is the subset of
        // [acceptableFieldCount] that is a toggled-ON CONFLICT field, the
        // derivation [DiscogsReviewCopy.acceptLabel] keys its "replace N"
        // naming on (its own KDoc). These feed the LIVE CTA below ONLY. The
        // post-write Applied line is
        // a CONSTANT ([DiscogsReviewCopy.DETAIL_APPLIED_LABEL]), never a
        // recomputed count, so a toggle/repick/Retain after the write can
        // not silently rewrite the acknowledgment of a completed overwrite.
        val acceptableFieldCount = effectiveCandidate.actionableFields.count { fieldAcceptState[it] == true }
        val conflictAcceptedCount = effectiveCandidate.conflictFields.count { fieldAcceptState[it] == true }

        when (writeState) {
            WriteVisibleState.Applied -> StatusLine(DiscogsReviewCopy.DETAIL_APPLIED_LABEL, WarmWhiteAccent)
            is WriteVisibleState.AppliedWithNote -> StatusLine(writeState.message, WarmWhiteAccent)
            WriteVisibleState.InFlight -> CogitatingDots(
                label = DiscogsReviewCopy.WRITING_LABEL,
                style = MaterialTheme.typography.labelMedium,
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = LocalVoxDimensions.current.spacerXs),
            )
            is WriteVisibleState.RetryableFailure -> RetryStatusLine(writeState.message, onRetry)
            is WriteVisibleState.DoNotRetryFailure -> StatusLine(writeState.message, DimWhite)
            is WriteVisibleState.GrantReadOnly -> RetryStatusLine(writeState.message, LocalRegrantFolder.current, GrantedTreeStrings.CTA_ALLOW_WRITING)
            WriteVisibleState.Idle -> Unit
        }

        // Every field's toggle is suppressed (rendered, but
        // non-interactive) until a genuinely multi-candidate song's edition
        // is pinned; a single-candidate song has nothing to pick, so its
        // rows are live from the start (needsPick is only ever true for a
        // multi-candidate song, DiscogsReviewViewModel.requiresPick's own
        // predicate).
        //
        // FILL toggles are gated the same way as CONFLICT ones.
        // `setSelectedCandidate`
        // clears EVERY touched toggle (fill and conflict alike) on repick
        // with no feedback (that function's own KDoc, "the strictly SAFER
        // superset"), so a listener who toggled a FILL field off before
        // picking an edition would see it silently reset back to its
        // default the moment they picked, a surprise, not a decision. Gating
        // FILL toggles the SAME way as CONFLICT ones removes the
        // whole class of silent resets: nothing is interactively touchable
        // pre-pick, so there is nothing to silently wipe.
        val toggleEnabled = !needsPick

        // The mismatch marker's own derivation: the SAME YEAR
        // comparison already built for the read-back field set
        // (the data is already co-located at the comparison call site):
        // a candidate-year-vs-song-year CONFLICT already IS a
        // pressing/recording disagreement; this just gives it its own,
        // standalone, non-inline row instead of only the inline
        // per-field CONFLICT caption further down the list.
        val yearComparison = effectiveCandidate.comparisons.find { it.field == EnrichmentField.YEAR }
        val mismatchActive = yearComparison?.isConflict == true

        // Tier-1 (release facts) / Tier-2 (credits) in-list
        // section split, never a flat 15-19-row wall. CREDIT_FIELDS is the
        // exact Tier-2 set (the ratified write-set: COMPOSER/
        // PRODUCER/ENGINEER/MIXER); everything else (the original six +
        // four track-level + RELEASE_DATE/STYLE/COUNTRY/BARCODE/MEDIA) is
        // Tier-1.
        val (creditComparisons, releaseComparisons) = effectiveCandidate.comparisons.partition { it.field in CREDIT_FIELDS }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding),
            verticalArrangement = Arrangement.spacedBy(voxDims.spacerXxs),
        ) {
            // Full-parity build — the release picker, ONLY rendered for a
            // genuinely multi-candidate song (mirrors EnrichmentVerdictDetailScreen's
            // own `candidateCount > 1` gate exactly) — a single-candidate row
            // never had anything to pick and behaves exactly as before this
            // build.
            if (candidate.candidates.size > 1) {
                item(key = "edition-picker") {
                    DiscogsEditionPicker(
                        candidates = candidate.candidates,
                        selectedRank = selectedCandidateRank,
                        // A repick
                        // to a DIFFERENT edition that would discard touched
                        // field choices is confirmed first;
                        // an untouched repick, or
                        // re-tapping the current pick, proceeds with no
                        // friction.
                        onSelect = { newRank ->
                            if (hasTouchedFieldChoices && newRank != selectedCandidateRank) {
                                pendingRepickRank = newRank
                            } else {
                                onSelectCandidate(newRank)
                            }
                        },
                        egressConsentEnabled = discogsEgressConsentEnabled,
                        modifier = Modifier.padding(vertical = voxDims.spacerSm),
                    )
                }
            }
            // The pre-pick "why is
            // everything greyed out" hint, anchored HERE (top of the list,
            // directly under the picker) so the reason precedes the wall of
            // disabled rows §2.7b holds non-interactive until an edition is
            // pinned. Without it, the only explanation sits at the very bottom
            // beside the disabled Accept, reading as a broken screen on first
            // encounter (DiscogsReviewCopy.CHOOSE_EDITION_ROWS_LOCKED_HINT's
            // own KDoc). Only rendered while the pick is genuinely pending.
            if (needsPick) {
                item(key = "pick-first-hint") {
                    // DimWhite for
                    // parity with its bottom sibling CHOOSE_EDITION_EXPLANATION
                    // (:NEEDS_SELECTION_HINT / the disabled-Accept caption),
                    // which explains the SAME edition-pick gate; a
                    // WarmWhiteAccent primary-affordance tone here would read as a
                    // stronger call-to-action than its own twin. The picker
                    // above is the affordance; this is its explanatory caption.
                    Text(
                        DiscogsReviewCopy.CHOOSE_EDITION_ROWS_LOCKED_HINT,
                        style = MaterialTheme.typography.labelMedium,
                        color = DimWhite,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerSm),
                    )
                }
            }
            // The mismatch marker's OWN row, ahead of
            // every pressing-locked field.
            if (mismatchActive) {
                item(key = "mismatch-marker") { MismatchMarkerRow() }
            }
            // The "Select all / Clear all"
            // header, IMMEDIATELY ABOVE the field-comparison items() blocks
            // below. Mirrors EnrichmentVerdictDetailScreen's
            // own placement exactly, reusing the SAME shared component.
            // Suppressed for a genuine no-candidate row: [needsPick]'s own
            // sibling gate, `effectiveCandidate.actionableFields` is empty
            // whenever `!candidate.hasCandidates` (this screen's own
            // no-match-notice gate immediately below), so nothing to select.
            // "Clear all" calls
            // [onClearAll] ([DiscogsReviewViewModel.clearAll]'s forward),
            // NOT [onKeepAsIs] (this leg's [onKeepAsIs] is
            // local-only, and the SAME control must not read as two different
            // semantics across legs; see [onClearAll]'s own KDoc).
            // Pre-pick lock: the header
            // is `enabled = toggleEnabled` (the SAME `!needsPick` gate
            // every [DiscogsFieldRow] below it renders behind), closing
            // the side door a multi-candidate, not-yet-picked row otherwise
            // leaves open: without this, the header's master checkbox/"Clear
            // all" would stay live and could arm rank-0's fields even though
            // every row beneath it is locked pending a pick.
            if (effectiveCandidate.actionableFields.isNotEmpty()) {
                item(key = "select-all-header") {
                    val allSelected = effectiveCandidate.actionableFields.all { fieldAcceptState[it] == true }
                    SelectAllClearAllHeaderRow(
                        allSelected = allSelected,
                        onSelectAll = onSelectAll,
                        onClearAll = onClearAll,
                        enabled = toggleEnabled,
                        selectAllLabel = DiscogsReviewCopy.SELECT_ALL_FIELDS_LABEL,
                        clearAllLabel = DiscogsReviewCopy.CLEAR_ALL_FIELDS_LABEL,
                    )
                }
            }
            if (releaseComparisons.isNotEmpty()) {
                item(key = "section-release") { FieldSectionLabel(DiscogsReviewCopy.RELEASE_SECTION_LABEL) }
                items(releaseComparisons, key = { it.field }) { comparison ->
                    DiscogsFieldRow(comparison, fieldAcceptState, onToggleField, toggleEnabled, mismatchActive)
                }
            }
            if (creditComparisons.isNotEmpty()) {
                item(key = "section-credits") { FieldSectionLabel(DiscogsReviewCopy.CREDITS_SECTION_LABEL) }
                items(creditComparisons, key = { it.field }) { comparison ->
                    DiscogsFieldRow(comparison, fieldAcceptState, onToggleField, toggleEnabled, mismatchActive)
                }
            }
            // A genuine no-candidate song has an
            // EMPTY `comparisons` list (no release to compare against at
            // all), so neither `releaseComparisons` nor `creditComparisons`
            // above ever renders a single item; the list would otherwise
            // sit entirely blank, reading as a broken screen rather than "we
            // checked and found nothing." Mirrors this screen's own
            // needsPick/CHOOSE_EDITION_ROWS_LOCKED_HINT posture of always
            // naming a non-interactive state explicitly rather than leaving
            // it silent.
            if (!candidate.hasCandidates) {
                item(key = "no-match-notice") {
                    // The
                    // "why" behind a genuine no-match, one tap away. Mirrors
                    // registry.B2's shipped default-48dp IconButton(Icons.Outlined.Info)
                    // idiom; EqControlHeader.kt's AutoEQ-profile info button
                    // is the genuine precedent for this exact shape. Default 48dp touch target (no per-site
                    // `.size(...)` shrink; this is not a dense data-row, so
                    // neither RenderPipelineCard.kt's B2 Exception 2 (18dp
                    // shrink) nor AssayReveal.kt's B2a (whole-row-tap,
                    // decorative Icon, no IconButton at all) applies here).
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerLg),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            DiscogsReviewCopy.NO_MATCH_DETAIL_EXPLANATION,
                            style = MaterialTheme.typography.bodyMedium,
                            color = DimWhite,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        IconButton(onClick = { showNoMatchInfoDialog = true }) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = DiscogsReviewCopy.NO_MATCH_INFO_DIALOG_TITLE,
                                tint = DimWhite,
                            )
                        }
                    }
                }
            }
        }

        if (needsPick) {
            Text(
                DiscogsReviewCopy.CHOOSE_EDITION_EXPLANATION,
                style = MaterialTheme.typography.labelMedium,
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXxs),
            )
        } else if (acceptableFieldCount == 0 && effectiveCandidate.actionableFields.isNotEmpty()) {
            // Toggling every field
            // off disables Accept; this hint is distinct from
            // needsPick's own (mutually exclusive: this only renders once
            // a pick, if needed, already exists).
            Text(
                DiscogsReviewCopy.NEEDS_SELECTION_HINT,
                style = MaterialTheme.typography.labelMedium,
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXxs),
            )
        }
        // The `!candidate.hasCandidates` branch
        // does NOT render DiscogsReviewCopy.NO_MATCH_DETAIL_EXPLANATION a
        // SECOND time here beside the disabled Accept button. The
        // list-body instance above (beside the tap-to-expand info affordance)
        // is the natural anchor; a listener reading the "why" already
        // saw it once scrolling the list, and the disabled-button context here is
        // already explained by that same fact plus the visibly-empty field
        // list above it.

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
                Text(DiscogsReviewCopy.KEEP_AS_IS_LABEL, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Button(
                onClick = onAccept,
                enabled = writeState != WriteVisibleState.InFlight && acceptableFieldCount > 0 && !needsPick,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = WarmWhiteAccent.copy(alpha = 0.14f),
                    contentColor = WarmWhiteAccent,
                    disabledContainerColor = DimWhite.copy(alpha = 0.06f),
                    disabledContentColor = DimWhite,
                ),
            ) {
                Text(DiscogsReviewCopy.acceptLabel(acceptableFieldCount, conflictAcceptedCount), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        // A repick that would discard the listener's touched
        // field choices is confirmed here before §2.7b's toggle-reset
        // fires, so a deliberate overwrite decision can never vanish silently.
        pendingRepickRank?.let { newRank ->
            RepickResetDialog(
                onConfirm = {
                    onSelectCandidate(newRank)
                    pendingRepickRank = null
                },
                onDismiss = { pendingRepickRank = null },
            )
        }

        // The No-Match
        // tap-to-expand info affordance's own dialog. Mirrors registry.B2's
        // shipped default-48dp IconButton(Icons.Outlined.Info) + AlertDialog
        // idiom; EqControlHeader.kt's AutoEQ-profile info dialog is the
        // genuine precedent (AssayReveal.kt is registry.B2a:
        // whole-row-tap, decorative Icon, no IconButton; and
        // RenderPipelineCard.kt uses B2 Exception 2's 18dp shrink; neither is
        // the same idiom). A new local dialog only, no shared composable, no
        // consolidation of the existing instances.
        if (showNoMatchInfoDialog) {
            AlertDialog(
                onDismissRequest = { showNoMatchInfoDialog = false },
                containerColor = MatteBlack,
                modifier = Modifier.auramiteBorder(),
                title = { VoxDialogTitle(DiscogsReviewCopy.NO_MATCH_INFO_DIALOG_TITLE) },
                text = {
                    // The dialog body
                    // needs a bounded max-height, not just verticalScroll:
                    // the ~500-char NO_MATCH_CAUSE_EXPLANATION paragraph with
                    // verticalScroll but no heightIn cap would let the dialog window
                    // itself grow to fit content; at Compact-Short x
                    // fontScale 2.0 the confirm button could push off-
                    // screen. heightIn(max = 480.dp) ahead of verticalScroll
                    // caps the dialog and lets the body scroll independently,
                    // mirroring CleanupDuplicatesDialog.kt's idiom.
                    Column(
                        modifier = Modifier
                            .heightIn(max = 480.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            DiscogsReviewCopy.NO_MATCH_CAUSE_EXPLANATION,
                            style = MaterialTheme.typography.bodyMedium,
                            color = DimWhite,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showNoMatchInfoDialog = false }) {
                        Text(DiscogsReviewCopy.NO_MATCH_INFO_DIALOG_DISMISS, color = WarmWhiteAccent)
                    }
                },
            )
        }
    }
}

/** The repick-reset confirmation. Shown only
 *  when a listener with TOUCHED field choices switches to a different edition;
 *  §2.7b resets those choices on repick, and this names that consequence
 *  before it happens rather than after (a silent reset
 *  could vanish a deliberate overwrite decision unnoticed). Shell mirrors the
 *  canonical [com.voxmachinaaudio.player.ui.dialogs.HvcAbsentDialog]
 *  (AlertDialog + [auramiteBorder] + [VoxDialogTitle]). */
@Composable
private fun RepickResetDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(DiscogsReviewCopy.REPICK_RESET_DIALOG_TITLE) },
        text = {
            Text(
                DiscogsReviewCopy.REPICK_RESET_DIALOG_BODY,
                color = SoftWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(DiscogsReviewCopy.REPICK_RESET_CONFIRM_LABEL, color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(DiscogsReviewCopy.REPICK_RESET_CANCEL_LABEL, color = SoftWhite)
            }
        },
    )
}

/**
 * **A genuine outcome dispatch, not a hardcoded `isConflict = false` /
 * two-branch `matched` split.**
 * Reads
 * [DiscogsFieldComparison.outcome] directly, the ONE classification
 * [DiscogsFieldComparison.isFillable]/`isConflict` already derive from
 * (that property's own KDoc), rather than re-deriving `matched` locally,
 * so this row and the data layer's own classification can never drift.
 *
 * **CONFLICT rows render distinctly (§2.7), never like a
 * FILL row**, via [EnrichmentFieldComparisonRow]'s own amber tint + a
 * Discogs-voiced [DiscogsReviewCopy.CONFLICT_EXPLANATION] (§2.7c
 * double-touch disclosure) or, pre-pick, [DiscogsReviewCopy.CONFLICT_NEEDS_PICK_EXPLANATION]
 * instead. **§2.7b edition-gating:** the row itself (and its amber tint)
 * still renders when [toggleEnabled] is `false`; only the toggle is
 * suppressed ([EnrichmentFieldComparisonRow]'s own `enabled` param), never
 * the whole row genericized away.
 *
 * **Marker↔conflict link:** when [mismatchActive]
 * and this row is BOTH a CONFLICT AND one of the surviving
 * pressing-locked, conflict-CAPABLE fields
 * ([PRESSING_LOCKED_CONFLICT_FIELDS]; CATALOG_NUMBER is the sole survivor,
 * since BARCODE/credits are blind-write-only per §15 and structurally cannot
 * classify CONFLICT at all), a linked caption
 * ties it back to the standalone [MismatchMarkerRow] above.
 *
 * **MATCH vs KEEP_MINE differ.** MATCH gets
 * [EnrichmentReviewCopy.ALREADY_MATCHES][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.ALREADY_MATCHES]
 * (the component's own default caption); KEEP_MINE gets
 * [DiscogsReviewCopy.KEEP_MINE_CAPTION], "Found nothing new on Discogs —
 * your value stands," a materially different fact from "already matches
 * what was found."
 */
@Composable
private fun DiscogsFieldRow(
    comparison: DiscogsFieldComparison,
    toggleState: Map<EnrichmentField, Boolean>,
    onToggleField: (EnrichmentField) -> Unit,
    toggleEnabled: Boolean,
    mismatchActive: Boolean,
) {
    val outcome = comparison.outcome
    val isConflict = outcome == DiscogsFieldOutcome.CONFLICT
    val showsLinkedNote = mismatchActive && isConflict && comparison.field in PRESSING_LOCKED_CONFLICT_FIELDS
    Column {
        EnrichmentFieldComparisonRow(
            field = comparison.field,
            currentValue = comparison.currentValue,
            proposedValue = comparison.fetchedValue,
            checked = toggleState[comparison.field] ?: false,
            actionable = outcome == DiscogsFieldOutcome.FILL || isConflict,
            isConflict = isConflict,
            onToggle = { onToggleField(comparison.field) },
            matched = outcome == DiscogsFieldOutcome.MATCH || outcome == DiscogsFieldOutcome.KEEP_MINE,
            noMatchFound = outcome == DiscogsFieldOutcome.NO_DATA,
            enabled = toggleEnabled,
            matchedCaption = if (outcome == DiscogsFieldOutcome.KEEP_MINE) DiscogsReviewCopy.KEEP_MINE_CAPTION else EnrichmentReviewCopy.ALREADY_MATCHES,
            conflictExplanation = if (toggleEnabled) DiscogsReviewCopy.CONFLICT_EXPLANATION else DiscogsReviewCopy.CONFLICT_NEEDS_PICK_EXPLANATION,
        )
        if (showsLinkedNote) {
            Text(
                text = DiscogsReviewCopy.MISMATCH_LINKED_FIELD_NOTE,
                style = MaterialTheme.typography.labelSmall,
                color = MismatchMarker,
                modifier = Modifier.padding(start = LocalVoxDimensions.current.horizontalPadding, bottom = LocalVoxDimensions.current.spacerXxs),
            )
        }
    }
}

/** The lightweight in-list section label. Deliberately NOT a
 *  full [VoxScreenHeader]: a plain uppercase caption
 *  scaling by [LocalVoxDimensions], not a screen-level title with its own
 *  lux underline; the list already has ONE such header for the whole
 *  screen ([VoxScreenHeader] at the top of [DiscogsVerdictDetailScreen]). */
@Composable
private fun FieldSectionLabel(title: String) {
    val voxDims = LocalVoxDimensions.current
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall,
        color = WarmWhiteAccent.copy(alpha = 0.7f),
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        modifier = Modifier.fillMaxWidth().padding(top = voxDims.spacerSm, bottom = voxDims.spacerXxs),
    )
}

/** The pressing/recording-year mismatch marker's own,
 *  standalone row: a [MarkerPill] (registry.M2, reused — never a bespoke
 *  pill) at a color token DISTINCT from the confidence pill's own
 *  Exact/Possible/Weak range ([MismatchMarker], never [DiscogsReviewCopy.confidenceColor]'s
 *  own palette), non-interactive, plus its standing explanation. */
@Composable
private fun MismatchMarkerRow() {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerXxs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MarkerPill(label = DiscogsReviewCopy.MISMATCH_MARKER_LABEL, color = MismatchMarker)
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXxs))
        Text(
            text = DiscogsReviewCopy.MISMATCH_MARKER_EXPLANATION,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
        )
    }
}

/** Tier-2 (credits): the exact §15-ratified credit-field set. */
private val CREDIT_FIELDS = setOf(EnrichmentField.COMPOSER, EnrichmentField.PRODUCER, EnrichmentField.ENGINEER, EnrichmentField.MIXER)

/** Marker↔conflict-field link: the original
 *  "barcode, catalog, credits" framing (§2.4) predates §15's
 *  BLIND-WRITE-BY-DESIGN policy, under which BARCODE and every credit field
 *  carry a `null` [DiscogsFieldComparison.currentValue] and so can never
 *  classify CONFLICT at all ([DiscogsFieldComparison.isConflict]'s own
 *  KDoc). CATALOG_NUMBER is the sole surviving pressing-locked field that
 *  IS conflict-capable post-§15; the narrowing is deliberate. */
private val PRESSING_LOCKED_CONFLICT_FIELDS = setOf(EnrichmentField.CATALOG_NUMBER)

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
private fun RetryStatusLine(message: String, onRetry: () -> Unit, actionLabel: String = DiscogsReviewCopy.RETRY_ACTION_LABEL) {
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
