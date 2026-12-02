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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow
import com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome
import com.voxmachinaaudio.player.ui.components.AcoustIdAttestationDialog
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.VoxCheckbox
import com.voxmachinaaudio.player.ui.components.EnrichmentCurrentArt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.FieldOutcomeMatch
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.TierPossibleMatch
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionTab
import com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmitUiState
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * "Contribute to AcoustID" surface.
 *
 * **Reuses existing shells:** the per-candidate row
 * ([CandidateArtRow]) mirrors [EnrichmentReviewQueueScreen]'s `ReadyQueueRow`
 * SHELL (leading art tile ([EnrichmentCurrentArt], 44dp/4dp) + title/artist
 * column, rounded clip + selection background) but adds a LEADING selection
 * checkbox and carries NO verdict/tier/status (a no-match cohort has no
 * verdict to tier). `ReadyQueueRow` itself is deliberately NOT reused verbatim:
 * its substance is coupled to [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier]
 * verdict data these [SubmittableFingerprintCandidate] rows do not carry, so
 * forcing that shape here would be shoehorning. The two share about a dozen lines
 * of shell boilerplate across two files; a THIRD such row is the signal to
 * extract a shared `SelectableArtRow` primitive, not before.
 * The key-entry form reuses the `OutlinedTextField` + `PasswordVisualTransformation`
 * idiom [ScrobblingSectionSettings][com.voxmachinaaudio.player.ui.screens.ScrobblingSectionSettings]'s
 * ListenBrainz/Last.fm user-token fields established, the SAME "outbound
 * write under the listener's own account credential" shape.
 *
 * **Layout.** Two shapes, gated on whether a key is present:
 * - Key-entry form: a `verticalScroll` [Column] so the "Save key" button
 *   cannot be pushed off-screen at small width + large font scale.
 * - Key present: FIXED header/disclosure/tabs/controls with the candidate
 *   (or Submitted-ledger) `LazyColumn` as the SOLE scroll region, mirroring
 *   [EnrichmentReviewQueueScreen]'s fixed-controls + single-scroll shape, so
 *   the submit button and Select-all stay PINNED and reachable no matter how
 *   long the list. The list `LazyColumn` takes remaining height via
 *   `Modifier.weight(1f)`; there is NO outer `verticalScroll` in this branch,
 *   so no nested-scroll contention.
 *
 * **Two states, gated on [userKeyPresent] OR on [changingKey]** (the
 * [AcoustIdSubmissionCopy.KEY_SAVED_CHANGE_ACTION] affordance).
 * With no key stored yet, or while [changingKey] is true,
 * this screen shows the key-entry form; once a key is stored and the
 * listener is not actively changing it, it shows the candidate list +
 * attestation-gated submit. The entry LeafRow on [MetadataArtworkScreen]
 * that reaches this screen is gated on the SUBMISSION CONSENT toggle alone;
 * key presence is handled here, inside this screen, not as a
 * second reachability gate at the entry row.
 *
 * **"No silent submission"**: [onSubmitTap] never calls the real
 * submit path directly; it only opens [AcoustIdAttestationDialog], whose OWN
 * `onConfirm` is the sole route to [onConfirmSubmit].
 *
 * **Full disclosure reachable from THIS screen:**
 * an expandable "Learn more"
 * block renders [AcoustIdSubmissionCopy.DISCLOSURE_BODY] in full, on demand,
 * regardless of which of the two states above is showing; the disclosure
 * describes the ACT of contributing, not either state specifically.
 */
@Composable
fun AcoustIdSubmissionScreen(
    userKeyPresent: Boolean,
    onSaveKey: (String) -> Unit,
    onRemoveKey: () -> Unit,
    candidates: List<SubmittableFingerprintCandidate>,
    selectedSongIds: Set<Long>,
    onToggleSelected: (songId: Long, selected: Boolean) -> Unit,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
    submitState: AcoustIdSubmitUiState,
    onConfirmSubmit: () -> Unit,
    onDismissSubmitResult: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    // Whether the local fingerprint-compute AND
    // network-egress toggles (Metadata & Artwork) are BOTH on, i.e. whether
    // this list could ever be non-empty right now. Drives
    // AcoustIdSubmissionCopy.emptyListBody's branch (distinct from the
    // genuine "all caught up" empty case). Defaults true so existing
    // previews/tests that don't care about this axis keep rendering the
    // "all caught up" copy.
    upstreamTogglesOn: Boolean = true,
    // The two-tab surface.
    // Defaulted so every preview/Compose-test construction site (none
    // of which cares about the Submitted tab) stays source-compatible and
    // keeps rendering the Unsubmitted tab.
    selectedTab: AcoustIdSubmissionTab = AcoustIdSubmissionTab.UNSUBMITTED,
    onSelectTab: (AcoustIdSubmissionTab) -> Unit = {},
    submittedRows: List<SubmittedContributionRow> = emptyList(),
) {
    val voxDims = LocalVoxDimensions.current
    var changingKey by rememberSaveable { mutableStateOf(false) }

    ReadingColumnHost(modifier = modifier) {
        if (!userKeyPresent || changingKey) {
            // Key-entry form — a verticalScroll Column so the "Save key" button
            // cannot be pushed off-screen at small width + large font scale.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = voxDims.spacerMd),
            ) {
                VoxScreenHeader(title = AcoustIdSubmissionCopy.SCREEN_TITLE, onBack = onBack)
                Spacer(modifier = Modifier.height(voxDims.spacerLg))
                DisclosureLearnMoreBlock()
                Spacer(modifier = Modifier.height(voxDims.spacerMd))
                KeyEntryBody(
                    onSaveKey = { key ->
                        changingKey = false
                        onSaveKey(key)
                    },
                )
            }
        } else {
            // Key present: FIXED header/disclosure/tabs/controls; the candidate
            // (or Submitted-ledger) list is the SOLE scroll region, so the submit
            // button + Select-all stay PINNED and reachable no matter how long
            // the list. Mirrors
            // EnrichmentReviewQueueScreen's fixed-controls + single-LazyColumn
            // shape; NO outer verticalScroll in this branch.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = voxDims.spacerMd),
            ) {
                VoxScreenHeader(title = AcoustIdSubmissionCopy.SCREEN_TITLE, onBack = onBack)
                Spacer(modifier = Modifier.height(voxDims.spacerLg))
                DisclosureLearnMoreBlock()
                Spacer(modifier = Modifier.height(voxDims.spacerMd))
                // Two selectable tab controls up top (registry.L2
                // mode-selector strip; see SubmissionTabSelector's KDoc).
                SubmissionTabSelector(
                    selectedTab = selectedTab,
                    unsubmittedCount = candidates.size,
                    submittedCount = submittedRows.size,
                    onSelectTab = onSelectTab,
                )
                Spacer(modifier = Modifier.height(voxDims.spacerMd))
                when (selectedTab) {
                    AcoustIdSubmissionTab.UNSUBMITTED -> CandidateListBody(
                        candidates = candidates,
                        selectedSongIds = selectedSongIds,
                        onToggleSelected = onToggleSelected,
                        onSelectAll = onSelectAll,
                        onSelectNone = onSelectNone,
                        submitState = submitState,
                        onConfirmSubmit = onConfirmSubmit,
                        onDismissSubmitResult = onDismissSubmitResult,
                        onRemoveKey = onRemoveKey,
                        onChangeKey = { changingKey = true },
                        upstreamTogglesOn = upstreamTogglesOn,
                    )
                    AcoustIdSubmissionTab.SUBMITTED -> SubmittedLedgerBody(rows = submittedRows)
                }
            }
        }
    }
}

/**
 * The two-segment control ("two selectable tab controls up top;
 * not a filter-chip row, not a wholesale `TabRow`, not an
 * `EnrichmentReviewQueueScreen` fork").
 *
 * **Reuses `LibraryScreen`'s own `ViewModeSelector` shape (registry.L2
 * "mode-selector tab strip zone": `Row` + `weight(1f)` per [FilterChip], equal-width
 * peer options), the codebase's ALREADY-canonical selectable-tab-strip
 * idiom**, adapted from four peer options down
 * to two. Deliberately NOT [MarkerPill] (that component is a passive,
 * non-clickable display marker; `MarkerPill`'s own KDoc: "marks the status
 * of an item within a list row", never a `onClick`-driven control) and
 * deliberately NOT a fresh hand-rolled pill `Box` (reuse the forged visual).
 * The selected
 * chip carries [FilterChip]'s own default M3 `selected` state styling, the
 * SAME default-color posture `ViewModeSelector`'s own peer chips use (no
 * custom [androidx.compose.material3.FilterChipDefaults] override there
 * either).
 */
@Composable
private fun SubmissionTabSelector(
    selectedTab: AcoustIdSubmissionTab,
    unsubmittedCount: Int,
    submittedCount: Int,
    onSelectTab: (AcoustIdSubmissionTab) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            // 48dp touch-target floor
            // (registry.L2 discrete-point-target invariant), matching
            // ArtificersAnnexScreen's own established
            // minimumInteractiveComponentSize() idiom for FilterChip rows.
            // weight(1f) first so the Row still
            // splits width equally between the two chips; the interactive-
            // size floor is then enforced within that allocated width.
            modifier = Modifier.weight(1f).minimumInteractiveComponentSize(),
            selected = selectedTab == AcoustIdSubmissionTab.UNSUBMITTED,
            onClick = { onSelectTab(AcoustIdSubmissionTab.UNSUBMITTED) },
            label = {
                Text(
                    text = AcoustIdSubmissionCopy.tabLabel(AcoustIdSubmissionCopy.TAB_UNSUBMITTED_TITLE, unsubmittedCount),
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
            selected = selectedTab == AcoustIdSubmissionTab.SUBMITTED,
            onClick = { onSelectTab(AcoustIdSubmissionTab.SUBMITTED) },
            label = {
                Text(
                    text = AcoustIdSubmissionCopy.tabLabel(AcoustIdSubmissionCopy.TAB_SUBMITTED_TITLE, submittedCount),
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

/**
 * Submitted tab body. Read-only
 * ledger: no checkboxes, no actions. Like [CandidateListBody], its `LazyColumn` takes the
 * remaining height via `Modifier.weight(1f)`, the SOLE scroll region under
 * the fixed header/tabs (class KDoc "Layout" note), not an inner scroller
 * nested in an outer `verticalScroll`.
 */
@Composable
private fun ColumnScope.SubmittedLedgerBody(rows: List<SubmittedContributionRow>) {
    val voxDims = LocalVoxDimensions.current
    if (rows.isEmpty()) {
        Text(
            AcoustIdSubmissionCopy.SUBMITTED_EMPTY_BODY,
            style = MaterialTheme.typography.bodyMedium,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth().padding(voxDims.spacerLg),
        )
        return
    }

    // Mirrors SanctumScreen's own DacLaurel date-rendering idiom
    // (`DateFormat.getDateInstance(SHORT, Locale.getDefault())`, `remember`'d
    // once) rather than a fresh date-formatting invention.
    val dateFormatter = remember { DateFormat.getDateInstance(DateFormat.SHORT, Locale.getDefault()) }

    LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
        items(rows, key = { it.songId }) { row ->
            SubmittedLedgerRow(row, dateFormatter)
        }
    }
}

@Composable
private fun SubmittedLedgerRow(row: SubmittedContributionRow, dateFormatter: DateFormat) {
    val voxDims = LocalVoxDimensions.current
    val title = row.title.ifBlank { AcoustIdSubmissionCopy.UNTITLED_SONG_LABEL }
    val label = if (row.artist.isNotBlank()) "$title — ${row.artist}" else title

    // A "queued" row is one PendingEnrichmentDao.observeSubmittedRows
    // admits that has not been acked yet (row.submittedAtMs == null). The
    // display status is derived from THAT field, never from
    // row.submissionStatus: that column stays null for a queued row too, so
    // keying off it would misclassify a queued row as an
    // unrecognized/defensive-fallback status (see
    // AcoustIdSubmissionCopy.submissionStatusLabel's own KDoc).
    val displayStatus = if (row.submittedAtMs == null) "queued" else row.submissionStatus
    val displayDateMs = row.submittedAtMs ?: row.attestedAtMs

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerSm)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = SoftWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
        ) {
            Text(
                dateFormatter.format(Date(displayDateMs)),
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite,
            )
            MarkerPill(
                label = AcoustIdSubmissionCopy.submissionStatusLabel(displayStatus),
                color = submissionStatusColor(displayStatus),
            )
        }
    }
    HorizontalDivider(color = DimWhite.copy(alpha = 0.1f))
}

/** [displayStatus] -> [MarkerPill] color; reuses the app's own existing
 *  semantic color tokens ([DimWhite] neutral-earliest, [TierPossibleMatch]
 *  amber-in-progress, [FieldOutcomeMatch] green-success, [WarmWhiteAccent]
 *  neutral-terminal) rather than declaring new ones, mirroring
 *  [AcoustIdSubmissionCopy.submissionStatusLabel]'s own "fall back to the
 *  sent reading" defensive posture for a null/unrecognized value.
 *
 *  `"queued"` uses [DimWhite],
 *  the row's own already-established neutral/dim tone (date text, divider),
 *  read here as "earliest, not yet in flight" rather than minting a new
 *  color. */
private fun submissionStatusColor(displayStatus: String?): androidx.compose.ui.graphics.Color = when (displayStatus) {
    "queued" -> DimWhite
    "pending" -> TierPossibleMatch
    "imported" -> FieldOutcomeMatch
    "sent" -> WarmWhiteAccent
    else -> WarmWhiteAccent
}

/**
 * A "Learn more"
 * affordance that opens the FULL [AcoustIdSubmissionCopy.DISCLOSURE_BODY] in a
 * DIALOG, the same text folded (as a summary) into [AcoustIdAttestationDialog]
 * and reflected as its own section in
 * [com.voxmachinaaudio.player.ui.screens.PrivacyPolicyScreen]. This is the
 * one of the three homes reachable WITHOUT leaving this screen.
 *
 * **A dialog, not an inline expansion.**
 * The key-present view is a FIXED, non-scrolling Column (so the
 * submit button / Select-all / list stay pinned); an inline-growing disclosure
 * body there would push those pinned controls off a small screen. A dialog
 * cannot contest the fixed-controls height budget, and its own body scrolls if
 * long.
 */
@Composable
private fun DisclosureLearnMoreBlock() {
    var showDialog by rememberSaveable { mutableStateOf(false) }

    TextButton(onClick = { showDialog = true }) {
        Text(
            AcoustIdSubmissionCopy.DISCLOSURE_LEARN_MORE_ACTION,
            color = WarmWhiteAccent,
            style = MaterialTheme.typography.labelSmall,
        )
    }
    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle(AcoustIdSubmissionCopy.DISCLOSURE_LEARN_MORE_ACTION) },
            text = {
                Text(
                    AcoustIdSubmissionCopy.DISCLOSURE_BODY,
                    style = MaterialTheme.typography.bodyMedium,
                    color = DimWhite,
                )
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(AcoustIdSubmissionCopy.DISMISS_RESULT_ACTION, color = WarmWhiteAccent)
                }
            },
        )
    }
}

@Composable
private fun KeyEntryBody(onSaveKey: (String) -> Unit) {
    val voxDims = LocalVoxDimensions.current
    val uriHandler = LocalUriHandler.current
    // Security: `remember`, NOT `rememberSaveable` — a personal AcoustID key must
    // never be serialized into the savedInstanceState Bundle (plaintext, system-managed
    // task state, outside the encrypted keystore). Matches the ListenBrainz token field's
    // posture; a mid-entry rotation losing a half-typed key is the correct trade for a secret.
    var keyInput by remember { mutableStateOf("") }

    Text(
        AcoustIdSubmissionCopy.KEY_ENTRY_HEADER,
        style = MaterialTheme.typography.bodyLarge,
        color = WarmWhiteAccent,
    )
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    // The "acoustid.org" reference is a
    // real tappable link (ACTION_VIEW, via LocalUriHandler) rather than
    // inert prose naming a site the listener would have to retype by hand.
    Text(
        AcoustIdSubmissionCopy.KEY_ENTRY_BODY,
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    TextButton(onClick = { uriHandler.openUri(ACOUSTID_SIGNUP_URL) }) {
        Text(
            ACOUSTID_SIGNUP_LINK_LABEL,
            color = WarmWhiteAccent,
            style = MaterialTheme.typography.bodySmall,
        )
    }
    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    OutlinedTextField(
        value = keyInput,
        onValueChange = { keyInput = it },
        label = {
            Text(
                AcoustIdSubmissionCopy.KEY_ENTRY_FIELD_LABEL,
                color = DimWhite,
                style = MaterialTheme.typography.bodySmall,
            )
        },
        textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(
            onDone = {
                if (keyInput.isNotBlank()) onSaveKey(keyInput.trim())
            },
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = SoftWhite,
            unfocusedTextColor = SoftWhite,
            cursorColor = WarmWhiteAccent,
            focusedBorderColor = WarmWhiteAccent,
            unfocusedBorderColor = DimWhite.copy(alpha = 0.3f),
            focusedLabelColor = WarmWhiteAccent,
            unfocusedLabelColor = DimWhite,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    Button(
        onClick = { if (keyInput.isNotBlank()) onSaveKey(keyInput.trim()) },
        enabled = keyInput.isNotBlank(),
    ) {
        Text(AcoustIdSubmissionCopy.KEY_ENTRY_SAVE_ACTION)
    }
}

@Composable
private fun ColumnScope.CandidateListBody(
    candidates: List<SubmittableFingerprintCandidate>,
    selectedSongIds: Set<Long>,
    onToggleSelected: (songId: Long, selected: Boolean) -> Unit,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
    submitState: AcoustIdSubmitUiState,
    onConfirmSubmit: () -> Unit,
    onDismissSubmitResult: () -> Unit,
    onRemoveKey: () -> Unit,
    onChangeKey: () -> Unit,
    upstreamTogglesOn: Boolean,
) {
    val voxDims = LocalVoxDimensions.current
    var showAttestation by rememberSaveable { mutableStateOf(false) }
    // A lightweight confirm before removing the stored
    // key, matching the app's own Last.fm/ListenBrainz sign-out confirm
    // idiom (ScrobblingSectionSettings) rather than an unconfirmed
    // one-tap destructive action.
    var showRemoveKeyConfirm by rememberSaveable { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(AcoustIdSubmissionCopy.KEY_SAVED_HINT, style = MaterialTheme.typography.bodySmall, color = DimWhite)
        Row {
            TextButton(onClick = onChangeKey) {
                Text(AcoustIdSubmissionCopy.KEY_SAVED_CHANGE_ACTION, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = { showRemoveKeyConfirm = true }) {
                Text(AcoustIdSubmissionCopy.KEY_SAVED_REMOVE_ACTION, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    // Submit affordance hoisted ABOVE the candidate list:
    // with a long candidate list the bottom-anchored button was unreachable
    // without a long scroll, so it sits directly below the divider,
    // centered, always visible. Renders INDEPENDENT of candidates.isEmpty():
    // Queued/Done/InFlight are transient outcomes of a Contribute that just
    // fired; only the Idle "Contribute" button itself stays list-gated (a
    // zero-count button over an empty list is not a meaningful affordance).
    // The empty-state MESSAGE below stays gated on submitState == Idle so it
    // never stacks under a fresh "Queued" confirmation.
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (submitState) {
            AcoustIdSubmitUiState.InFlight -> Text(
                AcoustIdSubmissionCopy.SUBMIT_IN_FLIGHT_LABEL,
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                textAlign = TextAlign.Center,
            )
            AcoustIdSubmitUiState.Queued -> {
                // The durable-enqueue
                // success path ("Contribute ENQUEUES only"). No
                // synchronous per-song status to report; the Submitted ledger
                // is where a resolved status eventually surfaces.
                Text(
                    AcoustIdSubmissionCopy.SUBMIT_QUEUED_MESSAGE,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = onDismissSubmitResult) {
                    Text(AcoustIdSubmissionCopy.DISMISS_RESULT_ACTION, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
                }
            }
            is AcoustIdSubmitUiState.Done -> {
                Text(
                    submitResultMessage(submitState.outcome),
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = onDismissSubmitResult) {
                    Text(AcoustIdSubmissionCopy.DISMISS_RESULT_ACTION, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
                }
            }
            AcoustIdSubmitUiState.Idle -> if (candidates.isNotEmpty()) {
                val selectedCount = selectedSongIds.size
                Button(
                    onClick = { if (selectedCount > 0) showAttestation = true },
                    enabled = selectedCount > 0,
                ) {
                    Text(AcoustIdSubmissionCopy.submitButtonLabel(selectedCount))
                }
            }
        }
    }

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    if (candidates.isEmpty()) {
        // Empty-state MESSAGE gated on submitState == Idle:
        // a full Select-all Contribute lands on candidates == [] AND
        // submitState == Queued in the SAME recomposition; without this gate
        // the "Nothing to send" copy stacked atop the "Queued" confirmation.
        if (submitState == AcoustIdSubmitUiState.Idle) {
            Text(
                AcoustIdSubmissionCopy.emptyListBody(upstreamTogglesOn),
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                modifier = Modifier.fillMaxWidth().padding(voxDims.spacerLg),
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.spacerXs),
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
        ) {
            TextButton(onClick = onSelectAll) {
                Text(AcoustIdSubmissionCopy.SELECT_ALL_LABEL, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onSelectNone) {
                Text(AcoustIdSubmissionCopy.SELECT_NONE_LABEL, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
        ) {
            items(candidates, key = { it.songId }) { candidate ->
                CandidateArtRow(
                    candidate = candidate,
                    checked = candidate.songId in selectedSongIds,
                    onCheckedChange = { checked -> onToggleSelected(candidate.songId, checked) },
                )
            }
        }
    }

    if (showAttestation) {
        AcoustIdAttestationDialog(
            count = selectedSongIds.size,
            onConfirm = {
                showAttestation = false
                onConfirmSubmit()
            },
            onCancel = { showAttestation = false },
        )
    }

    if (showRemoveKeyConfirm) {
        RemoveKeyConfirmDialog(
            onConfirm = { showRemoveKeyConfirm = false; onRemoveKey() },
            onCancel = { showRemoveKeyConfirm = false },
        )
    }
}

/**
 * A single Unsubmitted candidate row, presented the same way as the enrichment
 * review-findings row ([EnrichmentReviewQueueScreen]'s `ReadyQueueRow`): a
 * leading album-art tile, then title over artist. NO status pill (a submission
 * candidate has no verdict/tier to report). A leading [VoxCheckbox] carries the
 * selection; the whole row is toggleable. 44dp art / 4dp corners mirror the
 * review row verbatim.
 */
@Composable
private fun CandidateArtRow(
    candidate: SubmittableFingerprintCandidate,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val title = candidate.title.ifBlank { AcoustIdSubmissionCopy.UNTITLED_SONG_LABEL }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(voxDims.spacerXs))
            .then(if (checked) Modifier.background(DimWhite.copy(alpha = 0.08f)) else Modifier)
            .toggleable(value = checked, onValueChange = onCheckedChange, role = Role.Checkbox)
            .padding(vertical = voxDims.spacerXs, horizontal = voxDims.spacerXs),
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoxCheckbox(checked = checked, onCheckedChange = null)
        EnrichmentCurrentArt(
            uri = candidate.albumArtUri,
            modifier = Modifier.size(44.dp),
            cornerRadiusDp = 4.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = SoftWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (candidate.artist.isNotBlank()) {
                Text(
                    candidate.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Matches [com.voxmachinaaudio.player.ui.screens.ScrobblingSectionSettings]'s
 *  own Last.fm/ListenBrainz sign-out confirmation shell (`AlertDialog` +
 *  [auramiteBorder] + [VoxDialogTitle]). Removing the stored key does not
 *  itself touch anything already submitted — it only clears local state and
 *  returns this screen to key-entry — but it is still a deliberate,
 *  hard-to-undo-in-the-moment action worth one confirm tap. */
@Composable
private fun RemoveKeyConfirmDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(AcoustIdSubmissionCopy.REMOVE_KEY_DIALOG_TITLE) },
        text = {
            Text(
                AcoustIdSubmissionCopy.REMOVE_KEY_DIALOG_BODY,
                color = DimWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(AcoustIdSubmissionCopy.KEY_SAVED_REMOVE_ACTION, color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(AcoustIdSubmissionCopy.REMOVE_KEY_DIALOG_CANCEL_ACTION, color = SoftWhite)
            }
        },
    )
}

private fun submitResultMessage(outcome: AcoustIdSubmissionOutcome): String = when (outcome) {
    // AcoustIdSubmissionOutcome is
    // narrowed to the two PRE-ENQUEUE guard cases only (class KDoc on that
    // sealed type); the success path is AcoustIdSubmitUiState.Queued,
    // handled as its own sibling branch above, never through this function.
    is AcoustIdSubmissionOutcome.FeatureFatal -> AcoustIdSubmissionCopy.SUBMIT_FEATURE_FATAL_MESSAGE
    AcoustIdSubmissionOutcome.ConsentRevoked -> AcoustIdSubmissionCopy.SUBMIT_CONSENT_REVOKED_MESSAGE
    // Fault-isolation outcome; [reason] is diagnostic-only, never
    // rendered verbatim (that outcome's own KDoc).
    is AcoustIdSubmissionOutcome.UnexpectedFailure -> AcoustIdSubmissionCopy.SUBMIT_UNEXPECTED_FAILURE_MESSAGE
}

private const val ACOUSTID_SIGNUP_URL = "https://acoustid.org/login"
private const val ACOUSTID_SIGNUP_LINK_LABEL = "Open acoustid.org"
