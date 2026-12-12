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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode
import com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow
import com.voxmachinaaudio.player.data.enrichment.review.isArtOffered
import com.voxmachinaaudio.player.data.enrichment.review.rowAlbum
import com.voxmachinaaudio.player.data.enrichment.review.rowAlbumArtist
import com.voxmachinaaudio.player.data.enrichment.review.rowArtist
import com.voxmachinaaudio.player.data.enrichment.review.rowTitle
import com.voxmachinaaudio.player.ui.components.CogitatingDots
import com.voxmachinaaudio.player.ui.components.EnrichmentCurrentArt
import com.voxmachinaaudio.player.ui.components.EnrichmentManifestDialog
import com.voxmachinaaudio.player.ui.components.EnrichmentResolvingRow
import com.voxmachinaaudio.player.ui.components.EnrichmentTierChipRow
import com.voxmachinaaudio.player.ui.components.FastScrollSidebar
import com.voxmachinaaudio.player.ui.components.LocalRegrantFolder
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.buildLetterIndexMap
import com.voxmachinaaudio.player.ui.components.VoxCheckbox
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * DEFENSIVE cap on the art-only-offered
 * queue row cue ([EnrichmentReviewCopy.NEW_COVER_ART_QUEUE_ROW_LABEL]'s own
 * `TextButton` in [ReadyQueueRow]) so a future copy change can never
 * starve the row's `weight(1f)` title/artist Column at Compact width. No
 * existing [LocalVoxDimensions] token fits a single-line button-label bound;
 * sized generously above the current ~12-char label so normal rendering is
 * unaffected and only a runaway string gets clipped.
 */
private val QueueRowArtCueMaxWidth = 120.dp

/**
 * Review Queue (list).
 *
 * `LazyColumn` over the reactive
 * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository.observeQueueRows]
 * `Flow` (NO Paging-3). Master→detail single-pane nav
 * (C8, mirrors [com.voxmachinaaudio.player.ui.screens.ManageDuplicatesScreen]
 * shape); this screen is hosted by `ReviewQueuePaneHost` (MainActivity.kt:5144),
 * which two-panes it on tablet-landscape via `TwoPaneHost` and collapses to
 * this single-pane rendering below the width floor; `DiscogsReviewPaneHost`
 * (MainActivity.kt:4579) mirrors the same treatment for its own queue.
 *
 * **Reachability.** This screen does not
 * gate its own rendering on egress consent, so the review queue is
 * always reachable (in step with [MetadataArtworkScreen]'s entry row, which
 * has no activation gate). Rendering already-fetched
 * rows is not a network action; the actual egress a review-and-accept can
 * trigger stays gated at its own egress-consent seam
 * (`EnrichmentFetchAdmission.isFetchAdmitted` in
 * [EnrichmentReviewViewModel.performAccept]). When [rows] is empty the empty
 * state carries the "why" ([EnrichmentReviewCopy.JOINT_REQUIREMENT_HINT] when
 * fingerprint-compute is off, else [EnrichmentReviewCopy.EMPTY_QUEUE_ALL_CAUGHT_UP]).
 *
 * [rowStates] threads
 * [WriteVisibleState] into the quick-accept row exactly as
 * [EnrichmentVerdictDetailScreen] already threads it, so a listener can tell a
 * dispatched quick-accept from a failed or still-in-flight one (a fire-once
 * `checked=false` [VoxCheckbox] with no feedback past the tap would not). See
 * [ReadyQueueRow] for the per-state affordance.
 *
 * **Bulk/tier accept: [onAcceptTier].** Selecting a tier
 * chip surfaces an "Apply to all shown" trigger; tapping it opens
 * [EnrichmentManifestDialog] (count + conflict callout, C5) rather than
 * dispatching directly. Apply then calls [onAcceptTier] with the currently
 * selected tier, which the Route layer wires to
 * [EnrichmentReviewViewModel.acceptTier].
 */
@Composable
fun EnrichmentReviewQueueScreen(
    rows: List<ReviewQueueRow>,
    rowStates: Map<Long, WriteVisibleState>,
    onOpenDetail: (songId: Long) -> Unit,
    onSingleVerdictAccept: (EnrichmentCandidate) -> Unit,
    onAcceptTier: (EnrichmentVerdictTier) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Resolves a candidate's CURRENT per-field toggle state
     * ([EnrichmentReviewViewModel.fieldAcceptStateFor]) so the bulk manifest
     * dialog can name songs whose ART toggle is actually ON in its
     * "replaces existing info" list. ART can never enter
     * [EnrichmentCandidate.verdict]`.conflicts` (that field's own
     * classification quirk; see [EnrichmentReviewCopy.ART_REPLACE_EXPLANATION]
     * KDoc), so a `verdict.conflicts`-only computation
     * would silently never name an ART-driven whole-picture-section replace.
     * Defaults to the pure [EnrichmentReviewViewModel.defaultFieldAcceptState]
     * (ART default-OFF, per that function's own AW-N3 rule) so
     * call sites without a live ViewModel (previews, screenshot tests) stay source-compatible.
     */
    fieldAcceptStateFor: (EnrichmentCandidate) -> Map<com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField, Boolean> =
        EnrichmentReviewViewModel::defaultFieldAcceptState,
    /**
     * The local fingerprint-compute toggle, live. `true` by default so
     * source-only/preview call sites (screenshot fixtures) stay source-
     * compatible and never show the joint-requirement hint by accident. The
     * production caller
     * ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]'s
     * Route wiring) always supplies the live
     * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.enrichmentEnabled]
     * value. Distinguishes the TWO reasons [rows] can be empty: genuinely
     * caught up, vs. never-populated because the fingerprint-compute toggle
     * is off (see [EnrichmentReviewCopy.JOINT_REQUIREMENT_HINT]'s own KDoc).
     */
    fingerprintComputeEnabled: Boolean = true,
    /** The song currently open in the tablet-landscape
     *  two-pane detail pane, so its row can carry a selected-state highlight
     *  (master/detail recognition-over-recall). `null` (default,
     *  and always in single-pane push-nav) = no row highlighted. */
    selectedSongId: Long? = null,
    /**
     * **Wires [MetadataSortMode] into the queue.**
     * The Route layer supplies [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.sortMode]
     * / [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.sortedQueueRows]
     * (via [rows]; the caller passes the ALREADY-sorted list) and
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.setSortMode].
     * Defaults preserve source compatibility for call sites that do not sort.
     */
    sortMode: MetadataSortMode = MetadataSortMode.TITLE,
    onSortModeChange: (MetadataSortMode) -> Unit = {},
    /**
     * **The picker's own live pick map** (song id -> picked rank),
     * threaded from
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.selectedCandidateRank].
     * A multi-candidate row absent from this map renders the "choose an
     * edition" affordance instead of the quick-accept checkbox (deliverable
     * 2: "surfaced from the queue row for `candidateCount>1`").
     */
    selectedCandidateRank: Map<Long, Int> = emptyMap(),
) {
    val voxDims = LocalVoxDimensions.current
    var selectedTier by rememberSaveable { mutableStateOf<EnrichmentVerdictTier?>(null) }
    var showExplainer by rememberSaveable { mutableStateOf(false) }
    var manifestTierTarget by rememberSaveable { mutableStateOf<EnrichmentVerdictTier?>(null) }
    var showSortDropdown by rememberSaveable { mutableStateOf(false) }
    // The A-Z scrubber's own
    // list state (reused FastScrollSidebar, LibraryScreen.kt's own wiring
    // shape: rememberLazyListState() + FastScrollSidebar in a Box aligned
    // to the trailing edge, LibraryScreen.kt:2645/2083/699).
    val listState = rememberLazyListState()

    Column(modifier = modifier.fillMaxSize().background(MatteBlack)) {
        VoxScreenHeader(title = EnrichmentReviewCopy.SCREEN_TITLE, onBack = onBack)
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        val readyCandidates = rows.filterIsInstance<ReviewQueueRow.Ready>().map { it.candidate }
        val counts = readyCandidates.groupingBy { it.verdict.tier }.eachCount()

        EnrichmentTierChipRow(
            counts = counts,
            totalCount = readyCandidates.size,
            selected = selectedTier,
            onSelect = { tier ->
                selectedTier = tier
                // STATUS sort is an "All"-tab-only pipeline
                // grouping; entering a single tier tab makes it a no-op AND
                // removes it from the sort dropdown, which would otherwise leave
                // the chip stuck reading "Sort: Status" with nothing selectable
                // (a control showing a state it can't account for). Reset to
                // TITLE so leaving the All tab drops out of Status cleanly.
                if (tier != null && sortMode == MetadataSortMode.STATUS) {
                    onSortModeChange(MetadataSortMode.TITLE)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )

        // The tier-filtered
        // view is computed BEFORE the Sort row, explainer body and Apply line
        // below, so the bulk-accept trigger's enabled state (not its
        // visibility) can be gated on what's actually in view rather than on
        // tier-selection alone.
        val visibleRows = rows.filter { row ->
            when (row) {
                is ReviewQueueRow.Resolving -> selectedTier == null
                is ReviewQueueRow.Ready -> selectedTier == null || row.candidate.verdict.tier == selectedTier
            }
        }
        // "Apply to all shown" must
        // never be live over a view with nothing acceptable to write: it is
        // still shown while a tier is selected, but greyed and inert (the
        // no-match/SILENT tab being the case: every row there is
        // tier SILENT, which [EnrichmentVerdictClassifier.classify] never
        // gives fills/conflicts, so [EnrichmentReviewViewModel.actionableFields]
        // is always empty). Reuses the SAME predicate [acceptTier]'s own
        // dispatch actually fires on: [EnrichmentReviewViewModel.requiresPick]
        // (a candidateCount>1 row with no pick is never dispatched) plus the
        // TOGGLE-aware dispatch check ([fieldAcceptStateFor]'s touched-or-default
        // state, at least one [EnrichmentReviewViewModel.actionableFields] read
        // `true`), the identical predicate [tierManifestDispatchCounts] counts
        // on. This MUST be the
        // toggle-aware check, not the raw fills+conflicts MEMBERSHIP count: a
        // tier composed entirely of untouched identity-suspect rows has
        // non-empty `actionableFields` on every row yet dispatches NOTHING
        // (every field defaults off), so a membership gate would leave a live
        // "Apply to all shown" whose manifest is 0/0 and whose Apply is a silent
        // no-op indistinguishable from success. Gating `enabled` on the dispatch
        // predicate greys and disarms the trigger exactly when the batch would
        // write nothing, for ANY zero-dispatch view (SILENT, all-requiresPick,
        // or all-identity-suspect).
        val hasAcceptableVisibleRow = visibleRows.any { row ->
            row is ReviewQueueRow.Ready &&
                rowHasDispatchableField(row.candidate, selectedCandidateRank[row.songId], fieldAcceptStateFor)
        }

        // The Sort chip shares ONE
        // row with the "What do these mean?" explainer; the "Apply to all
        // shown" bulk trigger sits on its own line beneath it (and beneath
        // the explainer body), start-aligned, so it is never squeezed on a
        // narrow phone.
        // Sort control reuses ManageDuplicatesScreen's VoxChip + DropdownMenu
        // shape (`ManageDuplicatesScreen.kt:359-415`).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // horizontalPadding (NOT minus spacerSm) so the Sort chip's left
                // edge lines up with the tier chips above: their row pads itself
                // by horizontalPadding minus the gutter width, so the chips start
                // exactly at horizontalPadding.
                .padding(horizontal = voxDims.horizontalPadding),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
            ) {
                Box {
                    VoxChip(
                        selected = false,
                        onClick = { showSortDropdown = true },
                        label = {
                            Text(
                                text = "Sort: ${EnrichmentReviewCopy.sortModeLabel(sortMode)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = WarmWhiteAccent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Filled.ArrowDropDown,
                                contentDescription = "Sort options",
                                modifier = Modifier.size(18.dp),
                                tint = WarmWhiteAccent.copy(alpha = 0.7f),
                            )
                        },
                    )
                    DropdownMenu(
                        expanded = showSortDropdown,
                        onDismissRequest = { showSortDropdown = false },
                        containerColor = MatteBlack,
                    ) {
                        // STATUS is a pipeline-monitor grouping, only offered
                        // in the "All" tab (no tier selected); a single tier
                        // tab is all-resolved, where a status sort is a no-op.
                        MetadataSortMode.entries
                            .filter { it != MetadataSortMode.STATUS || selectedTier == null }
                            .forEach { mode ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = EnrichmentReviewCopy.sortModeLabel(mode),
                                        color = if (mode == sortMode) WarmWhiteAccent else SoftWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (mode == sortMode) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                onClick = {
                                    onSortModeChange(mode)
                                    showSortDropdown = false
                                },
                            )
                        }
                    }
                }
                // The "What do these mean?" explainer, dismissible.
                VoxChip(selected = false, onClick = { showExplainer = !showExplainer }, label = {
                    Text(EnrichmentReviewCopy.EXPLAINER_LINK_LABEL, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
                })
            }
        }
        // The explainer body opens directly beneath the Sort row whose
        // "What do these mean?" chip toggles it.
        if (showExplainer) {
            Text(
                EnrichmentReviewCopy.EXPLAINER_BODY,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXs),
            )
        }
        // Bulk/tier accept (C5): shown whenever a tier is selected (chip
        // filter), so the list below never jumps; "all shown" is scoped to
        // that filter, mirroring EnrichmentTierChipRow's own selection state.
        // It is actionable only while that tier's visible rows actually have
        // something acceptable to write (see above); otherwise it is greyed
        // in place and cannot fire.
        selectedTier?.let { tier ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VoxChip(
                    selected = false,
                    enabled = hasAcceptableVisibleRow,
                    onClick = { manifestTierTarget = tier },
                    label = {
                        Text(
                            EnrichmentReviewCopy.ACCEPT_TIER_LABEL,
                            color = if (hasAcceptableVisibleRow) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    },
                )
            }
        }
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        if (visibleRows.isEmpty()) {
            // A bare "all caught up" reads
            // identically whether the queue is genuinely empty OR will
            // NEVER populate because the fingerprint-compute toggle is off
            // (JOINT_REQUIREMENT_HINT's own KDoc: "each step reports
            // success" all the way down). Distinguish the two.
            Text(
                if (fingerprintComputeEnabled) {
                    EnrichmentReviewCopy.EMPTY_QUEUE_ALL_CAUGHT_UP
                } else {
                    EnrichmentReviewCopy.JOINT_REQUIREMENT_HINT
                },
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                modifier = Modifier.fillMaxWidth().padding(voxDims.spacerLg),
            )
        } else {
            // The A-Z
            // scrubber, reusing FastScrollSidebar verbatim (not modified),
            // wired exactly like LibraryScreen's own AlbumListContent
            // (`LibraryScreen.kt:2645`): a Box hosting the LazyColumn plus
            // the sidebar aligned to the trailing edge, with the
            // LazyColumn's own end contentPadding reserving the sidebar's
            // 24.dp footprint so no row content sits underneath it.
            //
            // letterIndexMap tracks the ACTIVE sort mode: [rowTitle]/
            // [rowArtist]/[rowAlbum]/[rowAlbumArtist] (the SAME accessors
            // [sortReviewQueueRows] itself sorts by) resolve the display
            // value per row, and [visibleRows] is already in sorted order
            // ([rows] arrives pre-sorted from the Route, per this screen's own
            // `sortMode`/`onSortModeChange` param KDoc, and the tier filter
            // above preserves that order), which [buildLetterIndexMap]
            // requires (its own KDoc: "expects the list already in sorted
            // order").
            val letterIndexMap = remember(visibleRows, sortMode) {
                // Copy of LibraryScreen's non-alphabetical-sort handling — STATUS
                // groups rows by pipeline stage, not A-Z, so there is no letter
                // index. A null displayValue yields an emptyMap, and the
                // fast-scroll scrubber then hides via the isNotEmpty() render
                // guard below (LibraryScreen does the same for RECENT/FOLDER:
                // "the sidebar hides via the isEmpty() check").
                val displayValue: ((ReviewQueueRow) -> String)? = when (sortMode) {
                    MetadataSortMode.TITLE -> ::rowTitle
                    MetadataSortMode.ARTIST -> ::rowArtist
                    MetadataSortMode.ALBUM -> ::rowAlbum
                    MetadataSortMode.ALBUM_ARTIST -> ::rowAlbumArtist
                    MetadataSortMode.STATUS -> null
                }
                if (displayValue == null) emptyMap() else buildLetterIndexMap(visibleRows.map(displayValue))
            }
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = voxDims.horizontalPadding,
                        // Reserve the 24dp fast-scroll rail gutter ONLY when the
                        // rail is actually shown: under STATUS sort the rail
                        // hides (empty letterIndexMap), so no dead trailing space
                        // (completes the LibraryScreen conditional-padding copy).
                        end = voxDims.horizontalPadding + if (letterIndexMap.isNotEmpty()) 24.dp else 0.dp,
                        top = voxDims.spacerSm,
                        bottom = voxDims.spacerSm,
                    ),
                    verticalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
                ) {
                    items(visibleRows, key = { it.songId }) { row ->
                        when (row) {
                            is ReviewQueueRow.Resolving -> EnrichmentResolvingRow(
                                title = row.title,
                                artist = row.artist,
                                stageLabel = EnrichmentReviewCopy.resolvingLabel(row.stage),
                                existingAlbumArtUri = row.existingAlbumArtUri,
                            )
                            is ReviewQueueRow.Ready -> ReadyQueueRow(
                                candidate = row.candidate,
                                writeState = rowStates[row.songId] ?: WriteVisibleState.Idle,
                                onTap = { onOpenDetail(row.songId) },
                                onSingleVerdictAccept = { onSingleVerdictAccept(row.candidate) },
                                isSelected = row.songId == selectedSongId,
                                // "surfaced from the queue row
                                // for candidateCount>1". A pick already made for
                                // this song (the picker in detail) resolves via
                                // the SAME EnrichmentReviewViewModel.requiresPick
                                // predicate the accept paths already enforce.
                                hasPick = selectedCandidateRank.containsKey(row.songId),
                            )
                        }
                    }
                }
                if (letterIndexMap.isNotEmpty()) {
                    FastScrollSidebar(
                        letterIndexMap = letterIndexMap,
                        listState = listState,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
            }
        }

        manifestTierTarget?.let { tier ->
            // Manifest preview must not overcount: mirrors acceptTier's
            // own `.filter { !requiresPick(it) }` exclusion (EnrichmentReviewViewModel).
            // A candidateCount>1 row with no pick is NEVER
            // dispatched by acceptTier; counting it here
            // would show "Accept N songs / M fields" that overstates what
            // the Apply button actually writes.
            val tierCandidates = readyCandidates
                .filter { it.verdict.tier == tier }
                .filter { !EnrichmentReviewViewModel.requiresPick(it) }
            // Per-candidate
            // DISPATCHED field count, the SAME predicate acceptTier's own
            // acceptToggledFields dispatches on (fieldAcceptStateFor's
            // touched-or-default toggle state, filtered to actionableFields
            // where the toggle reads true), never the raw
            // actionableFields(fills+conflicts) MEMBERSHIP count. A
            // A conflict+fill row's defaultFieldAcceptState is
            // ALL-false (identitySuspect) and untouched, so its dispatched
            // count is ZERO here too, and the manifest's pre-commit
            // batch-disclosure ("Accept N songs / M fields") does not
            // overstate what tapping Apply actually writes.
            val (fieldCount, songCount) = tierManifestDispatchCounts(tierCandidates, fieldAcceptStateFor)
            // The
            // "replaces existing info" list is the UNION of hard-key text
            // CONFLICTs and any candidate whose ART toggle is currently ON
            // AND whose ART entry is a genuine offered SWAP
            // ([EnrichmentCandidate.isArtOffered]: the song already has art
            // and a differing cover was fetched). `ART in
            // verdict.fills` means the OPPOSITE of a replace (an art-LESS
            // song being offered its first cover, a plain add), so it can
            // not stand in for "this overwrites existing art";
            // `isArtOffered` is the only signal that is actually true when
            // ART would overwrite something.
            val textConflictTitles = tierCandidates.filter { it.verdict.conflicts.isNotEmpty() }.map { it.title }
            val artReplaceTitles = tierCandidates.filter { candidate ->
                isArtOverwrite(candidate, fieldAcceptStateFor(candidate))
            }.map { it.title }
            val conflictSongTitles = (textConflictTitles + artReplaceTitles).distinct()
            EnrichmentManifestDialog(
                songCount = songCount,
                fieldCount = fieldCount,
                conflictSongTitles = conflictSongTitles,
                onApply = {
                    onAcceptTier(tier)
                    manifestTierTarget = null
                },
                onCancel = { manifestTierTarget = null },
                // See [tierManifestIsOverwrite]'s own KDoc (honest mode-aware
                // confirm copy).
                isOverwrite = tierManifestIsOverwrite(tierCandidates, fieldAcceptStateFor),
            )
        }
    }
}

/**
 * **Honest mode-aware
 * confirm copy.**
 * `true` iff [EnrichmentReviewViewModel.acceptTier]'s own dispatch for
 * [tierCandidates] would genuinely overwrite at least one already-tagged
 * field: a text hard-key CONFLICT field currently toggled ON, or the ART
 * field toggled ON **for a candidate that is a genuine offered SWAP**
 * ([EnrichmentCandidate.isArtOffered]: the song already has a cover AND a
 * differing one was fetched). AcoustID carries no Replace MODE to fork on
 * (identity is atomic); unlike the Discogs sibling's
 * `applyMode == FILL_AND_REPLACE`, this asks the narrower, honest question
 * directly: will [onAcceptTier] actually write over something, or is every
 * candidate here either a plain fill/add or a still-untouched (default-OFF)
 * conflict.
 *
 * **`ART in verdict.fills` is NOT the overwrite signal.**
 * Per `buildFieldComparisons`/`isArtOffered`, an
 * ART entry only ever classifies FILL for an art-LESS song, a genuine add,
 * nothing to overwrite. The real "art already exists and would be replaced"
 * case classifies KEEP_MINE (soft field, excluded from `fills`/`conflicts`
 * entirely) and is surfaced solely through [EnrichmentCandidate.isArtOffered].
 * Testing `ART in verdict.fills && toggled[ART] == true` would have
 * it backwards: it would call an art-less ADD a "replace" and miss the
 * real swap case, which never carries ART in `fills` at all.
 *
 * **Membership vs. dispatch: why the text-conflict half of this is NOT
 * simply `tierCandidates.any { it.verdict.conflicts.isNotEmpty() }`.** A
 * conflict field defaults OFF and stays off unless a listener explicitly
 * toggled it ON in the detail screen first, so a candidate merely CARRYING
 * a conflict (the [textConflictTitles] membership list this function's own
 * call site still names for disclosure) does not mean
 * [EnrichmentReviewViewModel.acceptTier] will actually write it. This
 * function reads the LIVE toggle state via [fieldAcceptStateFor] for exactly
 * that reason: `false` (the common case, every conflict left at its
 * fill-only default, or an ART fill/add never toggled on) gets the heads-up
 * framing; a listener who genuinely armed a conflict, or an offered ART
 * swap, in detail still sees it named, honestly, as a replace. Extracted
 * (rather than inlined at the manifest call site) for direct
 * unit-testability, mirroring [tierManifestDispatchCounts]'s own "pure
 * predicate the row also reads" shape.
 */
internal fun tierManifestIsOverwrite(
    tierCandidates: List<EnrichmentCandidate>,
    fieldAcceptStateFor: (EnrichmentCandidate) -> Map<EnrichmentField, Boolean>,
): Boolean = tierCandidates.any { candidate ->
    val toggled = fieldAcceptStateFor(candidate)
    candidate.verdict.conflicts.any { toggled[it] == true } || isArtOverwrite(candidate, toggled)
}

/**
 * The ART-overwrite predicate, in a single site.
 * [artReplaceTitles] (the manifest's own disclosure list)
 * and [tierManifestIsOverwrite] (the confirm-copy honesty gate) both use
 * this predicate, so they cannot disagree:
 * `candidate.isArtOffered && toggled[EnrichmentField.ART] == true`, documented in full at
 * [tierManifestIsOverwrite]'s own block-level
 * KDoc above (the "`ART in verdict.fills` is NOT the overwrite signal"
 * section). `true` iff [candidate] is a genuine offered
 * cover SWAP ([EnrichmentCandidate.isArtOffered]; see that property's own
 * KDoc) AND its ART field currently reads toggled ON in [toggled] (the live
 * [fieldAcceptStateFor] state, never a default assumption).
 */
private fun isArtOverwrite(candidate: EnrichmentCandidate, toggled: Map<EnrichmentField, Boolean>): Boolean =
    candidate.isArtOffered && toggled[EnrichmentField.ART] == true

/**
 * `true` when [ReadyQueueRow]'s
 * quick-accept checkbox would be a silent no-op and must instead route to
 * detail. A conflict row's [conflictCount] > 0 means
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.defaultFieldAcceptState]'s
 * own identitySuspect gate defaults EVERY field off, so
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.singleVerdictAccept]
 * dispatches nothing (returns `null`) for it. Extracted (rather than
 * left inline) so it is directly unit-testable without a Compose harness,
 * mirroring [EnrichmentReviewViewModel.requiresPick]'s own "pure predicate the
 * row also reads" shape. `writeState == Applied` is excluded: a row already
 * Applied (via detail's own explicit per-field opt-in, which CAN dispatch a
 * conflict row's fields) shows that success normally rather than perpetually
 * prompting to "resolve" an already-resolved row. [WriteVisibleState.InFlight]
 * is likewise excluded: a conflict row with a write
 * mid-flight (dispatched from detail's own opt-in) falls to the sibling
 * checkbox branch, which renders it disabled (`enabled = writeState != InFlight`),
 * matching the in-flight discipline every other row honors rather than
 * surfacing a live "resolve" tap target over an active write.
 */
internal fun queueRowNeedsIdentityResolution(conflictCount: Int, writeState: WriteVisibleState): Boolean =
    conflictCount > 0 &&
        writeState != WriteVisibleState.Applied &&
        writeState !is WriteVisibleState.AppliedWithNote &&
        writeState != WriteVisibleState.InFlight

/**
 * `true` when [candidate] is a genuine offered cover SWAP
 * ([EnrichmentCandidate.isArtOffered]) that carries NOTHING else actionable
 * (`verdict.fills`/`verdict.conflicts` both empty): the exact row shape
 * [ReadyQueueRow]'s `fillCount`/`conflictCount`-gated count/checkbox would
 * render as no count, no cue, reading as "already done" when a cover swap
 * still awaits an opt-in decision. Extracted (rather than left inline) so it
 * is directly unit-testable without a Compose harness, mirroring
 * [queueRowNeedsIdentityResolution]'s own "pure predicate the row also
 * reads" shape.
 */
internal fun queueRowShowsNewCoverArtCue(candidate: EnrichmentCandidate): Boolean =
    candidate.isArtOffered && candidate.verdict.fills.isEmpty() && candidate.verdict.conflicts.isEmpty()

/**
 * The tier manifest's own
 * disclosed field/song counts ("Accept N songs / M fields"), computed from
 * the SAME predicate [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.acceptTier]'s
 * own `acceptToggledFields` actually dispatches on ([fieldAcceptStateFor]'s
 * touched-or-default toggle state, filtered to
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.actionableFields]
 * where the toggle reads `true`), never the raw `actionableFields`
 * (fills+conflicts) MEMBERSHIP count. A conflict+fill row's
 * `defaultFieldAcceptState` is ALL-false (identitySuspect) and untouched, so
 * its dispatched count is ZERO here too; this pre-commit batch-disclosure
 * does not overstate what tapping Apply actually writes. Extracted
 * (rather than left inline) so it is directly unit-testable without a
 * Compose harness. Returns `fieldCount to songCount`.
 */
/**
 * `true` when a bulk/tier accept
 * would ACTUALLY dispatch at least one field write for [candidate]: it is not a
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.requiresPick]
 * row (a multi-candidate row with no pick is never dispatched) AND at least one
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.actionableFields]
 * field reads `true` in [fieldAcceptStateFor]'s touched-or-default toggle state.
 * The SAME dispatch predicate the "Apply to all shown" trigger's visibility
 * rests on and that [tierManifestDispatchCounts] counts against, so the trigger
 * can NEVER surface a 0/0 manifest whose Apply is a silent no-op: an untouched
 * identity-suspect row (hard-key conflict, every field defaults off)
 * has non-empty `actionableFields` MEMBERSHIP yet dispatches nothing, and this
 * predicate correctly reads `false` for it. Extracted (rather than left inline)
 * so it is directly unit-testable without a Compose harness, mirroring
 * [queueRowNeedsIdentityResolution]'s own shape.
 */
internal fun rowHasDispatchableField(
    candidate: EnrichmentCandidate,
    selectedRank: Int?,
    fieldAcceptStateFor: (EnrichmentCandidate) -> Map<com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField, Boolean>,
): Boolean =
    !EnrichmentReviewViewModel.requiresPick(candidate, selectedRank) &&
        EnrichmentReviewViewModel.actionableFields(candidate)
            .any { fieldAcceptStateFor(candidate)[it] == true }

internal fun tierManifestDispatchCounts(
    tierCandidates: List<EnrichmentCandidate>,
    fieldAcceptStateFor: (EnrichmentCandidate) -> Map<com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField, Boolean>,
): Pair<Int, Int> {
    val dispatchedFieldCounts = tierCandidates.map { candidate ->
        val toggled = fieldAcceptStateFor(candidate)
        EnrichmentReviewViewModel.actionableFields(candidate).count { toggled[it] == true }
    }
    return dispatchedFieldCounts.sum() to dispatchedFieldCounts.count { it > 0 }
}

@Composable
private fun ReadyQueueRow(
    candidate: EnrichmentCandidate,
    writeState: WriteVisibleState,
    onTap: () -> Unit,
    onSingleVerdictAccept: () -> Unit,
    isSelected: Boolean = false,
    /** `true` when a pick already exists for this song
     *  (the picker in detail has been used at least once). Only meaningful
     *  when [EnrichmentCandidate.verdict]`.candidateCount > 1` — a
     *  single-candidate row ignores this entirely. */
    hasPick: Boolean = false,
) {
    // The SAME predicate every accept path gates on
    // (EnrichmentReviewViewModel.requiresPick), evaluated locally here since
    // this row only carries a bare `hasPick` flag, not the ViewModel itself.
    val needsPick = candidate.verdict.candidateCount > 1 && !hasPick
    val voxDims = LocalVoxDimensions.current
    val tierCopy = EnrichmentReviewCopy.tierCopy(candidate.verdict.tier)
    val fillCount = candidate.verdict.fills.size
    val conflictCount = candidate.verdict.conflicts.size
    // `fillCount`/`conflictCount` are BY
    // DESIGN never populated by an offered ART swap (isArtOffered's KEEP_MINE
    // classification never rides `verdict.fills`/`verdict.conflicts`; see
    // that property's own KDoc), so a title/artist/album/year-MATCH row whose
    // cover differs would render with NO count and NO cue, reading as
    // "already done" when it is not. `artOnlyOffered` names the exact gap,
    // an isArtOffered candidate with nothing else actionable, so the row
    // below can surface a distinct, tappable cue for it, mirroring
    // [needsPick]/[queueRowNeedsIdentityResolution]'s own "never a dead
    // control" posture: the quick-accept checkbox's OWN default state
    // ([EnrichmentReviewViewModel.defaultFieldAcceptState]) never arms ART,
    // so a bare checkbox here would tap-and-do-nothing exactly like a
    // conflict row's would.
    val artOnlyOffered = queueRowShowsNewCoverArtCue(candidate)
    // The pill carries the tier meaning on the list; the tier `.cue` (a second
    // gloss beside the MarkerPill) would restate the pill's own meaning, and on a
    // conflict row would sit redundantly beside the "Resolve match" button too.
    // The fuller `.cue` still shows in the
    // Verdict-Detail header and the "What do these mean?" explainer. The row's
    // trailing text carries ONLY the actionable count (non-redundant), and
    // is omitted entirely when there is no count (the pill stands alone);
    // recognition is served by the pill + explainer, not a gloss
    // that echoes the pill.
    val countDetail = when {
        conflictCount > 0 -> "$conflictCount conflict${if (conflictCount == 1) "" else "s"}"
        fillCount > 0 -> "$fillCount field${if (fillCount == 1) "" else "s"} ready"
        else -> null
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(voxDims.spacerXs))
            .then(if (isSelected) Modifier.background(DimWhite.copy(alpha = 0.08f)) else Modifier)
            .clickable(onClick = onTap)
            .padding(vertical = voxDims.spacerXs, horizontal = voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Field defect 2 — the row's leading art is the track's OWN CURRENT
        // embedded artwork (EnrichmentCandidate.existingAlbumArtUri), not the
        // fetched-candidate art. Rendered uniformly for every verdict state
        // (matched/contested/no-match) — only a genuinely art-less file falls
        // to the vinyl placeholder (EnrichmentCurrentArt's own KDoc).
        EnrichmentCurrentArt(
            uri = candidate.existingAlbumArtUri,
            modifier = Modifier.size(44.dp),
            cornerRadiusDp = 4.dp,
        )
        Spacer(modifier = Modifier.width(voxDims.spacerSm))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                candidate.title,
                style = MaterialTheme.typography.bodyLarge,
                color = SoftWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                candidate.artist,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.lead,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                MarkerPill(label = tierCopy.label, color = tierCopy.color)
                if (countDetail != null) {
                    Spacer(modifier = Modifier.width(voxDims.spacerXs))
                    Text(countDetail, style = MaterialTheme.typography.labelSmall, color = LocalTextContrastColors.current.lead, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            QuickAcceptStatusLine(writeState, onRetry = onSingleVerdictAccept)
        }
        // C3: single-verdict-accept, 48dp floor (spec §2). Fires the
        // default (FILL-on) toggle state without requiring the listener to
        // open detail first.
        //
        // **Reflects [writeState], never a
        // hardcoded `checked=false` reset.** Idle: normal tappable
        // unchecked box. InFlight: disabled, unchecked (mid-dispatch, no
        // double-tap). Applied and AppliedWithNote: disabled, CHECKED (done; the visible
        // "stuck" state IS the confirmation, mirrors detail's own
        // [EnrichmentReviewCopy.APPLIED_LABEL] treatment). A failure
        // (either bucket) swaps the checkbox for a compact retry/status
        // affordance ([QuickAcceptStatusLine] renders the message; the
        // checkbox itself would otherwise silently read as "never
        // attempted," the exact violation).
        // A multi-candidate row with no pick yet is
        // NEVER quick-acceptable (the ViewModel already refuses
        // the write, and this is the visible affordance half). A
        // dead/no-op checkbox would be worse than no control at all; the
        // row instead surfaces a tappable "Choose edition" prompt that opens
        // detail (the picker's only home), rather than silently inerting.
        if (needsPick) {
            TextButton(onClick = onTap) {
                Text(
                    EnrichmentReviewCopy.CHOOSE_EDITION_QUEUE_ROW_LABEL,
                    color = WarmWhiteAccent,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (fillCount > 0 || conflictCount > 0 || artOnlyOffered) {
            when (writeState) {
                is WriteVisibleState.RetryableFailure, is WriteVisibleState.DoNotRetryFailure -> Unit
                else -> {
                    // A conflict row's defaultFieldAcceptState defaults EVERY
                    // field off (EnrichmentReviewViewModel.defaultFieldAcceptState's
                    // own identitySuspect gate), so singleVerdictAccept
                    // dispatches NOTHING for it (returns null, fields empty);
                    // a live checkbox here would tap-and-do-nothing, no
                    // feedback. Mirrors the needsPick affordance above: swap
                    // the dead checkbox for a visible "Review to resolve"
                    // prompt that routes to detail, where the conflict is
                    // shown and can be resolved. A row already Applied (via
                    // detail's own explicit per-field opt-in, which CAN
                    // dispatch a conflict row's fields) still shows that
                    // success normally; this gate only blocks the QUEUE's
                    // own defaulted quick-accept, never a write already
                    // landed.
                    if (queueRowNeedsIdentityResolution(conflictCount, writeState)) {
                        // Floor the tap target at
                        // 48dp like the VoxCheckbox this branch replaces; a bare
                        // TextButton's M3 default min-height sits below the II.5
                        // touch floor.
                        TextButton(
                            onClick = onTap,
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        ) {
                            Text(
                                EnrichmentReviewCopy.RESOLVE_IDENTITY_QUEUE_ROW_LABEL,
                                color = WarmWhiteAccent,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else if (artOnlyOffered) {
                        // The SAME "never a
                        // dead control" posture as the resolve-identity
                        // branch above: an art-only-offered row's ART field
                        // defaults OFF ([EnrichmentReviewViewModel.defaultFieldAcceptState]'s
                        // own KDoc: ART is ALWAYS default-off, even when
                        // this row's ONLY actionable field), so
                        // [onSingleVerdictAccept] would dispatch NOTHING for
                        // it. ART itself stays strictly opt-in: this button
                        // never toggles it, only routes to detail where the
                        // swap can be reviewed and accepted explicitly.
                        // DEFENSIVE width
                        // bound so this trailing affordance can never
                        // starve the row's `weight(1f)` title Column, even if
                        // this copy grows later. `maxLines = 1` +
                        // `TextOverflow.Ellipsis` already handle degradation
                        // within the bound; the sibling edition/identity cues
                        // are shorter and unbounded, so the bound is scoped to
                        // this branch only.
                        TextButton(
                            onClick = onTap,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .widthIn(max = QueueRowArtCueMaxWidth),
                        ) {
                            Text(
                                EnrichmentReviewCopy.NEW_COVER_ART_QUEUE_ROW_LABEL,
                                color = WarmWhiteAccent,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        VoxCheckbox(
                            checked = writeState == WriteVisibleState.Applied || writeState is WriteVisibleState.AppliedWithNote,
                            enabled = writeState != WriteVisibleState.InFlight &&
                                writeState != WriteVisibleState.Applied &&
                                writeState !is WriteVisibleState.AppliedWithNote,
                            onCheckedChange = { onSingleVerdictAccept() },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                    }
                }
            }
        }
    }
}

/** The per-row status line beneath the tier/cue row: the visible half of
 *  the [ReadyQueueRow] behavior (the checkbox-swap half is inline above). A
 *  [WriteVisibleState.RetryableFailure] row shows its message with a retry
 *  button beneath it ([onRetry] re-dispatches [ReadyQueueRow]'s own quick-accept;
 *  never blind-retries a [WriteVisibleState.DoNotRetryFailure] row, per B5). */
@Composable
private fun QuickAcceptStatusLine(writeState: WriteVisibleState, onRetry: () -> Unit) {
    when (writeState) {
        WriteVisibleState.InFlight -> CogitatingDots(
            label = EnrichmentReviewCopy.WRITING_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = LocalTextContrastColors.current.secondary,
        )
        WriteVisibleState.Applied -> Text(
            EnrichmentReviewCopy.APPLIED_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = WarmWhiteAccent,
        )
        is WriteVisibleState.AppliedWithNote -> Text(
            writeState.message,
            style = MaterialTheme.typography.labelSmall,
            color = WarmWhiteAccent,
        )
        is WriteVisibleState.RetryableFailure ->
            StatusMessageWithAction(writeState.message, EnrichmentReviewCopy.RETRY_ACTION_LABEL, onRetry)
        is WriteVisibleState.DoNotRetryFailure -> Text(
            writeState.message,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
        )
        is WriteVisibleState.GrantReadOnly ->
            StatusMessageWithAction(writeState.message, GrantedTreeStrings.CTA_ALLOW_WRITING, LocalRegrantFolder.current)
        WriteVisibleState.Idle -> Unit
    }
}
