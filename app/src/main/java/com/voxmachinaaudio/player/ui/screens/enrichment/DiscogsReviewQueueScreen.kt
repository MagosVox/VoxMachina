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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsConfidenceTier
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsRowAlbum
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsRowAlbumArtist
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsRowArtist
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsRowTitle
import com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode
import com.voxmachinaaudio.player.ui.components.EnrichmentManifestDialog
import com.voxmachinaaudio.player.ui.components.FastScrollSidebar
import com.voxmachinaaudio.player.ui.components.LocalRegrantFolder
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.buildLetterIndexMap
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * Discogs review queue (full parity with the AcoustID review queue; CL-INV-9).
 *
 * **A SUMMARY row + drill-in** (reusing
 * [EnrichmentReviewQueueScreen]'s own master→detail shape): the per-field
 * "Field → value" preview, toggles, and edition picker
 * live on [DiscogsVerdictDetailScreen] only; this row keeps just the identity,
 * confidence pill, and fillable-count cue (mirrors [EnrichmentReviewQueueScreen]'s
 * own `ReadyQueueRow`, minus the leading art tile: Discogs carries no
 * existing-art field, class KDoc on [DiscogsReviewCandidate]).
 *
 * **Sort + A-Z scrubber**: [MetadataSortMode]/[sortMode]/[onSortModeChange]
 * and [com.voxmachinaaudio.player.ui.components.FastScrollSidebar] are reused
 * VERBATIM, wired the same shape as
 * [EnrichmentReviewQueueScreen]'s own Sort chip + [FastScrollSidebar] Box.
 *
 * **Confidence-tier FILTER chips.** Discogs carries no FILL/CONFLICT/CONTESTED/SILENT verdict
 * ladder (class KDoc on [DiscogsReviewCandidate]), but it offers the SAME kind of chip-row filter over its
 * OWN three CL-INV-9 confidence bands
 * ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier]:
 * Exact/Possible/Weak), reusing [com.voxmachinaaudio.player.ui.components.EnrichmentTierChipRow]'s
 * own grammar (parallel [com.voxmachinaaudio.player.ui.components.DiscogsTierChipRow],
 * that component's own class KDoc). STATUS sort is excluded once a tier
 * is selected, mirroring [EnrichmentReviewQueueScreen]'s own reconciliation:
 * a single tier's own rows are already all Ready, so a pipeline-stage
 * grouping is a no-op there.
 *
 * **Pre-write manifest confirmation.** The bulk "Fill all
 * shown" trigger (see [onFillAll]'s own param KDoc) mirrors
 * [EnrichmentReviewQueueScreen]: (a) it is only
 * offered once a confidence-tier chip is selected, never unscoped/queue-wide,
 * and (b) tapping it opens [EnrichmentManifestDialog] (song count + field
 * count) BEFORE [onFillAll] dispatches, rather than firing unscoped with zero
 * confirmation.
 *
 * **`conflictSongTitles` carries the real conflict list.**
 * Discogs' write policy lets a candidate carry a genuine
 * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate.conflictFields]
 * set (the six read-back fields only). The manifest derives the real
 * conflict count/titles, mirroring the AcoustID sibling's own
 * `tierCandidates.filter { it.verdict.conflicts.isNotEmpty() }` shape exactly
 * (see the dialog call site below). **The default-OFF conflict rule is unaffected by this**: the
 * bulk sweep's own dispatch never force-enables a conflict field
 * (an untouched conflict field defaults OFF, [DiscogsReviewViewModel.defaultFieldAcceptState]'s
 * own KDoc); this list is a disclosure of which VISIBLE songs carry a
 * conflict field at all, not a claim every one of them will be overwritten.
 *
 * **R-TWOPANE (two-pane tablet spine).** `MainActivity.kt`'s
 * `DiscogsReviewPaneHost` mirrors `ReviewQueuePaneHost` verbatim
 * (`decideTwoPane`/`TwoPaneHost`/`TwoPaneSpecs.DiscogsReview`); this
 * screen itself is the LEFT pane on a two-pane-qualifying width and the
 * whole surface on a narrow one, exactly like its AcoustID sibling.
 *
 * **CL-INV-9: the match-confidence signal is surfaced BEFORE the drill-in**
 * on every ready row, via [DiscogsReviewCopy.confidenceLabel]/
 * [DiscogsReviewCopy.confidenceColor] (three-way DISTINCT color: Exact/
 * Possible/Weak); a bare candidate is never presented as if identity were
 * certain.
 */
@Composable
fun DiscogsReviewQueueScreen(
    rows: List<DiscogsReviewRow>,
    rowStates: Map<Long, WriteVisibleState>,
    onOpenDetail: (songId: Long) -> Unit,
    onAccept: (songId: Long) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** The live `discogsEgressConsentEnabled` value,
     *  mirroring [EnrichmentReviewQueueScreen][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen]'s
     *  own `fingerprintComputeEnabled` param; distinguishes "consent OFF,
     *  will never populate" from "genuinely caught up" in the empty state
     *  below. Defaults `true` so any other call site stays source-compatible. */
    discogsEgressConsentEnabled: Boolean = true,
    /** Full-parity build — mirrors [EnrichmentReviewQueueScreen]'s own
     *  `sortMode`/`onSortModeChange` pair, wiring [MetadataSortMode] (reused
     *  verbatim, source-agnostic) into the Discogs queue. The Route layer
     *  supplies [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.sortMode]
     *  / `sortedQueueRows` (via [rows] — the caller passes the ALREADY-sorted
     *  list) and [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.setSortMode].
     *  Defaults preserve source compatibility for every pre-parity call site. */
    sortMode: MetadataSortMode = MetadataSortMode.TITLE,
    onSortModeChange: (MetadataSortMode) -> Unit = {},
    /** Full-parity build — the picker's own live pick map (song id -> picked
     *  rank), threaded from
     *  [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.selectedCandidateRank].
     *  A multi-candidate row absent from this map renders the "choose a
     *  release" affordance instead of the quick-accept button. */
    selectedCandidateRank: Map<Long, Int> = emptyMap(),
    /** "Fill all shown", GATED the same
     *  way [EnrichmentReviewQueueScreen]'s own "Apply to all shown" is: only
     *  offered once a confidence-tier chip is actually selected (mirrors
     *  that screen's own `selectedTier?.let { ... }` trigger exactly; see
     *  this composable's own manifest-dialog wiring below), scoped to that
     *  tier via [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.fillAll]'s
     *  `tier` parameter. Never reachable queue-wide (a tier is
     *  required) and always preceded by the pre-write confirmation.
     *  No-op default preserves source compatibility. */
    onFillAll: () -> Unit = {},
    /** [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.fillAllSummary]'s
     *  own live value, threaded through. `null` renders nothing (no fill-all
     *  has run, or it was dismissed). */
    fillAllSummary: String? = null,
    /** Dismisses [fillAllSummary] — wired to
     *  [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.dismissFillAllSummary]. */
    onDismissFillAllSummary: () -> Unit = {},
    /** Part A ("two-pane tablet spine") — the song currently open in the
     *  tablet-landscape two-pane detail pane, so its row can carry a
     *  selected-state highlight (mirrors [EnrichmentReviewQueueScreen]'s own
     *  `selectedSongId` param exactly). `null` (default, and always in
     *  single-pane push-nav) = no row highlighted. */
    selectedSongId: Long? = null,
    /** The confidence-tier
     *  filter's live selection, threaded from
     *  [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.selectedConfidenceTier].
     *  `null` (default) = "All", so call sites that do not filter
     *  stay source-compatible. */
    selectedConfidenceTier: DiscogsConfidenceTier? = null,
    /** Sets (or clears) [selectedConfidenceTier] — wired to
     *  [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.setSelectedConfidenceTier]. */
    onSelectConfidenceTier: (DiscogsConfidenceTier?) -> Unit = {},
    /** The pinned row's own
     *  live mode selection, threaded from
     *  [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.applyMode].
     *  Defaults [DiscogsApplyMode.FILL_ONLY] (never pre-selected
     *  Replace); call sites that do not pass it stay source-compatible. */
    applyMode: DiscogsApplyMode = DiscogsApplyMode.FILL_ONLY,
    /** Sets [applyMode] — wired to
     *  [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.setApplyMode]. */
    onApplyModeChange: (DiscogsApplyMode) -> Unit = {},
) {
    val voxDims = LocalVoxDimensions.current
    val uriHandler = LocalUriHandler.current
    var showSortDropdown by rememberSaveable { mutableStateOf(false) }
    // Mirrors EnrichmentReviewQueueScreen's own
    // `manifestTierTarget` state exactly: opening the manifest dialog is a
    // SEPARATE step from selecting the tier chip, so the confirmation always
    // shows before fillAll dispatches (class KDoc, "pre-write manifest
    // confirmation").
    var manifestTierTarget by rememberSaveable { mutableStateOf<DiscogsConfidenceTier?>(null) }
    // The A-Z scrubber's own list state.
    val listState = rememberLazyListState()

    Column(modifier = modifier.fillMaxSize().background(MatteBlack)) {
        VoxScreenHeader(title = DiscogsReviewCopy.REVIEW_QUEUE_SCREEN_TITLE, onBack = onBack)
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // Discogs REVIEW QUEUE ONLY, per
        // Discogs' own API Terms of Service (attribution). Mirrors AcoustIdSubmissionScreen's
        // own tappable-link pattern (TextButton + LocalUriHandler.openUri).
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                DiscogsReviewCopy.DATA_PROVIDED_BY_PREFIX,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
            TextButton(onClick = { uriHandler.openUri(DiscogsReviewCopy.DISCOGS_URL) }) {
                Text(
                    DiscogsReviewCopy.DISCOGS_LINK_LABEL,
                    color = WarmWhiteAccent,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // The confidence-tier
        // filter chip row, reusing EnrichmentTierChipRow's own grammar
        // (DiscogsTierChipRow's own class KDoc). Counts derive from the
        // Ready rows' own DiscogsConfidenceTier (discogsConfidenceTier,
        // same thresholds confidenceLabel/confidenceColor already key their
        // per-row pill on).
        //
        // readyCandidates below is deliberately built
        // from the RAW `rows` param, not the tier-filtered `visibleRows`
        // computed further down. This is INTENTIONAL: the chip row's own
        // counts must read as queue-wide totals ("Exact match · 3" out of
        // the WHOLE queue), not the count of whatever's currently filtered
        // into view; reading visibleRows
        // instead would make every non-"All" chip self-referentially show
        // its own selection's count against itself.
        val readyCandidates = rows.filterIsInstance<DiscogsReviewRow.Ready>().map { it.candidate }
        val tierCounts = readyCandidates.groupingBy {
            // FC-6/FC-4 — it.hasCandidates so a genuine no-match row (empty
            // candidate list, discogsBuildCandidate's own null-safe primary =
            // null shape) buckets into NO_MATCH, never WEAK by relevance-0.0
            // coincidence.
            discogsConfidenceTier(it.relevance, it.isExactMatch, it.hasCandidates)
        }.eachCount()
        com.voxmachinaaudio.player.ui.components.DiscogsTierChipRow(
            counts = tierCounts,
            totalCount = readyCandidates.size,
            selected = selectedConfidenceTier,
            onSelect = { tier ->
                onSelectConfidenceTier(tier)
                // Mirrors EnrichmentReviewQueueScreen's own reconciliation:
                // STATUS sort is an "All"-tab-only
                // pipeline grouping (Resolving rows are excluded from every
                // OTHER tab, so a STATUS sort under a tier filter would
                // group nothing but a single Ready bucket); entering a
                // single tier tab resets away from it so the Sort chip
                // never reads "Sort: Status" with a mode it can't usefully
                // account for.
                if (tier != null && sortMode == MetadataSortMode.STATUS) {
                    onSortModeChange(MetadataSortMode.TITLE)
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
        )
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // Review-queue parity/polish — the tier-filtered view, computed
        // BEFORE the fill-all trigger below (mirrors EnrichmentReviewQueueScreen's
        // own "visibleRows computed before the bulk-accept row" ordering) so
        // that trigger's own visibility gates on what's actually in view.
        // Resolving rows are visible ONLY under "All" (selectedConfidenceTier
        // == null) — they carry no tier yet, mirroring AcoustID's own
        // ReviewQueueRow.Resolving -> selectedTier == null branch exactly.
        val visibleRows = rows.filter { row ->
            when (row) {
                is DiscogsReviewRow.Resolving -> selectedConfidenceTier == null
                is DiscogsReviewRow.Ready ->
                    selectedConfidenceTier == null ||
                        discogsConfidenceTier(
                            row.candidate.relevance,
                            row.candidate.isExactMatch,
                            row.candidate.hasCandidates,
                        ) == selectedConfidenceTier
            }
        }

        // The Sort chip, mirroring EnrichmentReviewQueueScreen's
        // own FilterChip + DropdownMenu shape verbatim
        // (EnrichmentReviewQueueScreen.kt:293-350). "Fill
        // all shown" sits on the right, only surfaced when there is
        // genuinely something fillable AND pickable to write AMONG THE
        // VISIBLE (tier-filtered) rows (mirrors AcoustID's own
        // hasAcceptableVisibleRow guard, scoped to "has fillable fields"
        // ONLY). The six read-back fields have a
        // genuine CONFLICT-overwrite toggle (DiscogsReviewCandidate.conflictFields),
        // but the scoping is unaffected by that: a bulk sweep NEVER
        // force-enables a conflict field regardless
        // (DiscogsReviewViewModel.fillAll's own KDoc), so "has fillable
        // fields" remains the correct, narrower gate here on its own terms,
        // not because there is nothing else to gate on.
        //
        // This is also the exact set the
        // manifest dialog below counts (both read visibleRows, which is
        // already tier-filtered), so the trigger's own visibility and the
        // dialog's own song/field counts can never disagree.
        //
        // It reads [DiscogsReviewCandidate.bulkDispatchFields] (mode-aware)
        // instead of the raw `fillableFields.isNotEmpty()` check, so under
        // [DiscogsApplyMode.FILL_AND_REPLACE] a row whose ONLY actionable
        // field is a soft conflict (no independent fill) is correctly
        // counted as dispatchable too: the SAME function
        // [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.fillAll]'s
        // own eligibility filter reads, so this screen's own trigger
        // visibility / manifest counts can never drift from what Apply
        // actually dispatches.
        val dispatchableVisibleCandidates = visibleRows.filterIsInstance<DiscogsReviewRow.Ready>()
            .map { it.candidate }
            .filter { it.bulkDispatchFields(applyMode).isNotEmpty() }
            .filter { !DiscogsReviewViewModel.requiresPick(it, selectedCandidateRank[it.songId]) }
        val hasDispatchableRow = dispatchableVisibleCandidates.isNotEmpty()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                FilterChip(
                    selected = false,
                    onClick = { showSortDropdown = true },
                    label = {
                        Text(
                            text = "Sort: ${DiscogsReviewCopy.sortModeLabel(sortMode)}",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingIcon = {
                        Icon(
                            imageVector = Icons.Filled.ArrowDropDown,
                            contentDescription = "Sort options",
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MatteBlack,
                        labelColor = WarmWhiteAccent,
                        iconColor = WarmWhiteAccent.copy(alpha = 0.7f),
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = false,
                        borderColor = DimWhite.copy(alpha = 0.4f),
                    ),
                )
                DropdownMenu(
                    expanded = showSortDropdown,
                    onDismissRequest = { showSortDropdown = false },
                    containerColor = MatteBlack,
                ) {
                    // STATUS is a pipeline-monitor grouping, only offered in
                    // the "All" tab (no tier selected), mirroring
                    // EnrichmentReviewQueueScreen's own reconciliation
                    // (same rationale as the onSelect reset
                    // above).
                    MetadataSortMode.entries
                        .filter { it != MetadataSortMode.STATUS || selectedConfidenceTier == null }
                        .forEach { mode ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = DiscogsReviewCopy.sortModeLabel(mode),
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
            // Mirrors EnrichmentReviewQueueScreen's
            // own `selectedTier?.let { tier -> if (hasAcceptableVisibleRow) ... }`
            // gate EXACTLY: the Apply trigger is only offered once a tier
            // chip is selected (never in the unscoped "All" tab), and tapping
            // it opens the manifest dialog below rather than dispatching
            // directly. The label is mode-aware
            // ([DiscogsReviewCopy.applyAllLabel]).
            selectedConfidenceTier?.let { tier ->
                if (hasDispatchableRow) {
                    TextButton(onClick = { manifestTierTarget = tier }) {
                        // The FILL_AND_REPLACE label ("Fill & replace shown") is
                        // longer than the sibling FILL_ONLY one ("Fill all
                        // shown"), so it needs the overflow guard
                        // every sibling label in this file already carries
                        // (see the Sort chip's own Text above).
                        Text(
                            DiscogsReviewCopy.applyAllLabel(applyMode),
                            color = WarmWhiteAccent,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        // The Fill Only / Fill & Replace mode
        // selector: ONE MORE fixed row inside this outer Column, below the
        // Sort/Apply row above and above the LazyColumn(weight(1f)) sole-
        // scroll region further down (the pinned-controls idiom,
        // AcoustIdSubmissionScreen.kt's own `SubmissionTabSelector` shape).
        // Only rendered once a tier is selected,
        // mirroring the Apply trigger's own gate immediately above; with no
        // tier chosen there is no scoped sweep for a mode to govern.
        selectedConfidenceTier?.let {
            DiscogsApplyModeRow(
                mode = applyMode,
                onModeChange = onApplyModeChange,
                modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
            )
            // "Inform, never burden" — the standing caption, shown
            // only while Fill & Replace is the live selection, ahead of the
            // Apply tap.
            if (applyMode == DiscogsApplyMode.FILL_AND_REPLACE) {
                Text(
                    DiscogsReviewCopy.FILL_AND_REPLACE_CAPTION,
                    style = MaterialTheme.typography.labelSmall,
                    color = DimWhite,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXxs),
                )
            }
        }
        // The fill-all scope status
        // line, tappable-to-dismiss (mirrors the explainer toggle's own
        // lightweight TextButton-as-status idiom elsewhere on this surface).
        fillAllSummary?.let { summary ->
            Text(
                summary,
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXxs)
                    .clickable(onClick = onDismissFillAllSummary),
            )
        }
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        if (visibleRows.isEmpty()) {
            // A bare "no matches yet" reads identically
            // whether the queue is genuinely empty OR will NEVER populate
            // because the egress-consent toggle is off. Distinguish the two,
            // mirroring EnrichmentReviewQueueScreen's own
            // fingerprintComputeEnabled branch verbatim.
            Text(
                if (discogsEgressConsentEnabled) {
                    DiscogsReviewCopy.EMPTY_QUEUE_MESSAGE
                } else {
                    DiscogsReviewCopy.JOINT_REQUIREMENT_HINT
                },
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                modifier = Modifier.fillMaxWidth().padding(voxDims.spacerLg),
            )
        } else {
            // Full-parity build — the A-Z scrubber, reusing FastScrollSidebar
            // verbatim, wired exactly like EnrichmentReviewQueueScreen's own
            // Box+LazyColumn+FastScrollSidebar shape. discogsRowTitle/etc are
            // this file's own [sortDiscogsReviewRows] twin accessors —
            // [visibleRows] is the TIER-FILTERED view, itself derived from
            // [rows] which arrives pre-sorted from the Route (this screen's
            // own `sortMode`/`onSortModeChange` param KDoc), so it stays
            // sorted too — the ordering [buildLetterIndexMap] requires.
            val letterIndexMap = remember(visibleRows, sortMode) {
                val displayValue: (DiscogsReviewRow) -> String = when (sortMode) {
                    MetadataSortMode.TITLE -> ::discogsRowTitle
                    MetadataSortMode.ARTIST -> ::discogsRowArtist
                    MetadataSortMode.ALBUM -> ::discogsRowAlbum
                    MetadataSortMode.ALBUM_ARTIST -> ::discogsRowAlbumArtist
                    // STATUS groups by pipeline stage, not A-Z — no letter
                    // index (mirrors EnrichmentReviewQueueScreen's own STATUS
                    // handling; the sidebar hides via the isNotEmpty() guard
                    // below).
                    MetadataSortMode.STATUS -> return@remember emptyMap()
                }
                buildLetterIndexMap(visibleRows.map(displayValue))
            }
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = voxDims.horizontalPadding,
                        end = voxDims.horizontalPadding + if (letterIndexMap.isNotEmpty()) 24.dp else 0.dp,
                        top = voxDims.spacerSm,
                        bottom = voxDims.spacerSm,
                    ),
                    verticalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
                ) {
                    items(visibleRows, key = { it.songId }) { row ->
                        when (row) {
                            is DiscogsReviewRow.Ready -> ReadyQueueRow(
                                candidate = row.candidate,
                                // NOT defaulted to Idle
                                // here. `null`
                                // (never tapped) and an explicit
                                // WriteVisibleState.Idle (tapped, the
                                // re-derive found nothing left to
                                // fill) render differently.
                                writeState = rowStates[row.songId],
                                onTap = { onOpenDetail(row.songId) },
                                onAccept = { onAccept(row.songId) },
                                selectedRank = selectedCandidateRank[row.songId],
                                isSelected = row.songId == selectedSongId,
                                // The per-file override
                                // marker's own gate (the "left for
                                // per-file review" signal only reads as
                                // meaningful once Replace is the live mode;
                                // see [DiscogsReviewCopy.HARD_KEY_PER_FILE_MARKER_LABEL]'s
                                // own KDoc).
                                showPerFileReviewMarker = applyMode == DiscogsApplyMode.FILL_AND_REPLACE,
                            )
                            is DiscogsReviewRow.Resolving -> ResolvingRow(
                                title = row.songTitle,
                                artist = row.songArtist,
                                stage = row.stage,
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

        // The pre-write manifest, mirroring
        // EnrichmentReviewQueueScreen's own `manifestTierTarget?.let { tier
        // -> ... EnrichmentManifestDialog(...) }` placement exactly. Reuses
        // EnrichmentManifestDialog VERBATIM (the dialog's
        // own copy is source-generic, "Apply to N songs" / field-count /
        // named-conflicts, nothing AcoustID-specific baked in).
        manifestTierTarget?.let { tier ->
            // dispatchableVisibleCandidates already reads visibleRows, which
            // is tier-filtered to `selectedConfidenceTier`, the SAME tier
            // this dialog was opened for (the trigger above only sets
            // manifestTierTarget from the live selectedConfidenceTier, and
            // the tier chip row is unreachable while this modal dialog is
            // open), so no separate re-filter by the captured tier value is
            // needed here (unlike the AcoustID sibling, whose `onApply`
            // threads its own captured `tier` into `onAcceptTier(tier)`;
            // this screen's [onFillAll] is already a fixed closure over the
            // live `selectedConfidenceTier`, per its own param KDoc). See
            // the "manifest preview overcount" precedent this
            // mirrors (EnrichmentReviewQueueScreen.kt, `manifestTierTarget?.let`
            // block) for why counting the EXACT dispatchable set matters.
            //
            // [fieldCount] sums
            // [DiscogsReviewCandidate.bulkDispatchFields], the SAME mode-aware
            // set [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.fillAll]
            // actually dispatches, so this pre-commit disclosure can never
            // overstate (or understate) a Fill & Replace batch.
            val fieldCount = dispatchableVisibleCandidates.sumOf { it.bulkDispatchFields(applyMode).size }
            // The "will be overwritten" disclosure. Under
            // [DiscogsApplyMode.FILL_ONLY] this stays a heads-up:
            // it names every VISIBLE
            // song carrying ANY conflict field, an honest disclosure that a bulk
            // Fill-only sweep NEVER writes one, not a claim it
            // will. Under [DiscogsApplyMode.FILL_AND_REPLACE] this becomes a
            // genuine "will be overwritten" list, narrowed to
            // [DiscogsReviewCandidate.softConflictFields] (the
            // hard-key subset is EXCLUDED from every bulk sweep by
            // construction and never named here as if it would be touched).
            val conflictSongTitles = when (applyMode) {
                DiscogsApplyMode.FILL_ONLY -> dispatchableVisibleCandidates
                    .filter { it.conflictFields.isNotEmpty() }
                    .map { it.songTitle }
                    .distinct()
                DiscogsApplyMode.FILL_AND_REPLACE -> dispatchableVisibleCandidates
                    .filter { it.softConflictFields.isNotEmpty() }
                    .map { it.songTitle }
                    .distinct()
            }
            EnrichmentManifestDialog(
                songCount = dispatchableVisibleCandidates.size,
                fieldCount = fieldCount,
                conflictSongTitles = conflictSongTitles,
                onApply = {
                    onFillAll()
                    manifestTierTarget = null
                },
                onCancel = { manifestTierTarget = null },
                // Honest mode-aware
                // confirm copy: Discogs' own dispatch mode IS the
                // overwrite/non-overwrite fork: FILL_ONLY never touches a
                // differing field (the heads-up framing above is exactly
                // true of it); FILL_AND_REPLACE genuinely overwrites the
                // soft-conflict subset [conflictSongTitles] already narrows
                // to.
                isOverwrite = applyMode == DiscogsApplyMode.FILL_AND_REPLACE,
                // Tier-aware apply friction.
                // Gated on the
                // TIER itself (semantic), never a numeric count threshold:
                // a WEAK-tier sweep always carries the low-confidence caveat
                // regardless of how many songs/fields it touches.
                isWeakTier = tier == DiscogsConfidenceTier.WEAK,
            )
        }
    }
}

@Composable
private fun ReadyQueueRow(
    candidate: DiscogsReviewCandidate,
    writeState: WriteVisibleState?,
    onTap: () -> Unit,
    onAccept: () -> Unit,
    selectedRank: Int?,
    /** Part A ("two-pane tablet spine") — mirrors `EnrichmentReviewQueueScreen.ReadyQueueRow`'s
     *  own `isSelected` param exactly (row highlight for the adjacent
     *  two-pane detail selection). */
    isSelected: Boolean = false,
    /** `true` while the
     *  pinned row's live mode is [DiscogsApplyMode.FILL_AND_REPLACE] (the
     *  ONLY mode this marker's own meaning applies to; see
     *  [DiscogsReviewCopy.HARD_KEY_PER_FILE_MARKER_LABEL]'s own KDoc).
     *  Default `false` preserves source compatibility for the class's own
     *  Compose previews. */
    showPerFileReviewMarker: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    val fillable = candidate.fillableFields
    // Mirrors EnrichmentReviewQueueScreen.ReadyQueueRow's own
    // fillCount/conflictCount pair. A candidate whose fillableFields is
    // empty but conflictFields is NOT (fillable.isEmpty() &&
    // conflictFields.isNotEmpty()) is NOT "Already complete": a real,
    // listener-ratified overwrite decision is still pending; see the
    // affordance branch below.
    val conflictCount = candidate.conflictFields.size
    val needsPick = DiscogsReviewViewModel.requiresPick(candidate, selectedRank)
    val writeInFlight = writeState == WriteVisibleState.InFlight

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(voxDims.spacerXs))
            .then(if (isSelected) Modifier.background(DimWhite.copy(alpha = 0.08f)) else Modifier)
            .clickable(onClick = onTap)
            .padding(vertical = voxDims.spacerXs, horizontal = voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                candidate.songTitle,
                style = MaterialTheme.typography.bodyLarge,
                color = SoftWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                candidate.songArtist,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.lead,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                // CL-INV-9 — the match-quality signal, ahead of the
                // drill-in, on every row. Three-way DISTINCT color
                // (Exact/Possible/Weak).
                MarkerPill(
                    label = DiscogsReviewCopy.confidenceLabel(candidate.relevance, candidate.isExactMatch, candidate.hasCandidates),
                    color = DiscogsReviewCopy.confidenceColor(candidate.relevance, candidate.isExactMatch, candidate.hasCandidates),
                )
                // Mirrors
                // EnrichmentReviewQueueScreen.ReadyQueueRow's own
                // "the pill carries the tier meaning, the row's
                // trailing text is omitted entirely when there is no count"
                // shape: a genuine NO_MATCH row (candidate.hasCandidates ==
                // false) has nothing to cue at all: the "No match" pill above
                // already says everything there is to say, so [cueLine] is
                // `null` and nothing renders here, never the misleading
                // NOTHING_TO_FILL_LABEL ("Already complete").
                val cueLine = DiscogsReviewCopy.rowCueLine(fillable.size, conflictCount, candidate.hasCandidates)
                if (cueLine != null) {
                    Spacer(modifier = Modifier.width(voxDims.spacerXs))
                    Text(
                        cueLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalTextContrastColors.current.lead,
                    )
                }
                // The
                // per-file override marker (the "left for
                // per-file review" signal, [DiscogsReviewCandidate.hardKeyConflictFields]'s
                // own KDoc). Reuses [MarkerPill] verbatim, mirroring
                // [MISMATCH_MARKER_LABEL]'s own row placement.
                if (showPerFileReviewMarker && candidate.hardKeyConflictFields.isNotEmpty()) {
                    Spacer(modifier = Modifier.width(voxDims.spacerXs))
                    MarkerPill(
                        label = DiscogsReviewCopy.HARD_KEY_PER_FILE_MARKER_LABEL,
                        color = LocalTextContrastColors.current.lead,
                    )
                }
            }
            DiscogsQuickAcceptStatusLine(writeState, onRetry = onAccept)
        }
        if (needsPick) {
            TextButton(onClick = onTap) {
                Text(
                    DiscogsReviewCopy.CHOOSE_EDITION_QUEUE_ROW_LABEL,
                    color = WarmWhiteAccent,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (fillable.isNotEmpty()) {
            when (writeState) {
                is WriteVisibleState.RetryableFailure, is WriteVisibleState.DoNotRetryFailure -> Unit
                else -> TextButton(onClick = onAccept, enabled = !writeInFlight) {
                    Text(DiscogsReviewCopy.ACCEPT_LABEL, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
                }
            }
        } else if (conflictCount > 0) {
            // fillableFields is empty but conflictFields
            // is NOT: mirrors EnrichmentReviewQueueScreen.ReadyQueueRow's own
            // `fillCount > 0 || conflictCount > 0` affordance gate, but
            // Discogs' own conflict toggle lives ONLY on the detail screen
            // (no queue-row per-field UI at all); a quick-fill tap
            // here would dispatch the default toggle map (conflict OFF)
            // and silently resolve to
            // WriteVisibleState.Idle, writing nothing. Route to detail
            // instead of offering a control that writes nothing.
            TextButton(onClick = onTap) {
                Text(
                    DiscogsReviewCopy.CONFLICT_REVIEW_LABEL,
                    color = WarmWhiteAccent,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (candidate.hasCandidates) {
            Text(
                DiscogsReviewCopy.NOTHING_TO_FILL_LABEL,
                style = MaterialTheme.typography.labelSmall,
                color = LocalTextContrastColors.current.secondary,
            )
        }
        // A genuine NO_MATCH row
        // (candidate.hasCandidates == false, none of the branches above apply)
        // renders NOTHING in this trailing slot, mirroring the AcoustID
        // sibling's own zero-count SILENT row (EnrichmentReviewQueueScreen.kt's
        // `ReadyQueueRow`): the pill alone carries the meaning,
        // never a stray "Already complete" reading as "checked, found fine"
        // when the honest fact is "checked, found nothing."
    }
}

/**
 * The Fill Only / Fill & Replace mode selector. **Reuses
 * [AcoustIdSubmissionScreen][com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionScreen]'s
 * own `SubmissionTabSelector` shape verbatim (that composable's own
 * class KDoc "registry.L2 mode-selector tab strip
 * zone")**: two equal-width [FilterChip]s, `weight(1f)` each, floored at
 * [minimumInteractiveComponentSize]. Deliberately NOT a fresh segmented
 * control or a hand-rolled toggle Row.
 *
 * **Never pre-selected Replace.** [mode] is always caller-supplied
 * (the ViewModel's own [DiscogsApplyMode.FILL_ONLY] default), never defaulted
 * to Replace inside this composable itself.
 */
@Composable
private fun DiscogsApplyModeRow(
    mode: DiscogsApplyMode,
    onModeChange: (DiscogsApplyMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            modifier = Modifier.weight(1f).minimumInteractiveComponentSize(),
            selected = mode == DiscogsApplyMode.FILL_ONLY,
            onClick = { onModeChange(DiscogsApplyMode.FILL_ONLY) },
            label = {
                Text(
                    text = DiscogsReviewCopy.APPLY_MODE_FILL_ONLY_LABEL,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
        FilterChip(
            modifier = Modifier.weight(1f).minimumInteractiveComponentSize(),
            selected = mode == DiscogsApplyMode.FILL_AND_REPLACE,
            onClick = { onModeChange(DiscogsApplyMode.FILL_AND_REPLACE) },
            label = {
                Text(
                    text = DiscogsReviewCopy.APPLY_MODE_FILL_AND_REPLACE_LABEL,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }
}

@Composable
private fun ResolvingRow(title: String, artist: String, stage: DiscogsFetchStage) {
    val voxDims = LocalVoxDimensions.current
    // Aligned with ReadyQueueRow (which adds
    // `horizontal = voxDims.spacerXs` via its own clickable-row padding),
    // so a Resolving row's title sits at the same left edge as the Ready rows above
    // it in the SAME column. Matched here so every row's title/artist left
    // edge lines up regardless of pipeline stage.
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.spacerXs)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = SoftWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(artist, style = MaterialTheme.typography.bodySmall, color = LocalTextContrastColors.current.lead, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(DiscogsReviewCopy.resolvingLabel(stage), style = MaterialTheme.typography.labelSmall, color = LocalTextContrastColors.current.secondary)
    }
}

@Composable
private fun DiscogsQuickAcceptStatusLine(writeState: WriteVisibleState?, onRetry: () -> Unit) {
    when (writeState) {
        // `null` means this songId has NEVER been
        // dispatched (absent from the ViewModel's own rowStates map):
        // genuinely nothing to acknowledge, unlike an explicit
        // WriteVisibleState.Idle below (a real tap that resolved to
        // "nothing left to fill").
        null -> Unit
        WriteVisibleState.InFlight -> Text(
            DiscogsReviewCopy.WRITING_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = LocalTextContrastColors.current.secondary,
        )
        WriteVisibleState.Applied -> Text(
            DiscogsReviewCopy.APPLIED_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = WarmWhiteAccent,
        )
        is WriteVisibleState.AppliedWithNote -> Text(
            writeState.message,
            style = MaterialTheme.typography.labelSmall,
            color = WarmWhiteAccent,
        )
        is WriteVisibleState.RetryableFailure -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(writeState.message, style = MaterialTheme.typography.labelSmall, color = SoftWhite)
            TextButton(onClick = onRetry) {
                Text(DiscogsReviewCopy.RETRY_ACTION_LABEL, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
        }
        is WriteVisibleState.DoNotRetryFailure -> Text(
            writeState.message,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
        )
        is WriteVisibleState.GrantReadOnly -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(writeState.message, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = SoftWhite)
            TextButton(onClick = LocalRegrantFolder.current) {
                Text(GrantedTreeStrings.CTA_GRANT, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
        }
        // A genuine dispatched Idle (the
        // re-derive at accept time found nothing left to fill, e.g. another
        // source already filled the same field between this row's last
        // render and the tap). Rendering nothing at all would make the
        // tap look like a dropped touch.
        WriteVisibleState.Idle -> Text(
            DiscogsReviewCopy.NOTHING_LEFT_TO_FILL_MESSAGE,
            style = MaterialTheme.typography.labelSmall,
            color = LocalTextContrastColors.current.secondary,
        )
    }
}
