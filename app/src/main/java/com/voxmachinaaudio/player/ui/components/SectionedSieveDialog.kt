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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/** Test tag for the top scrim — always rendered. */
internal const val SECTIONED_SIEVE_TOP_SCRIM_TAG = "sectioned_sieve_top_scrim"

/** Test tag for the bottom scrim — conditional via [LazyListState.canScrollForward]. */
internal const val SECTIONED_SIEVE_BOTTOM_SCRIM_TAG = "sectioned_sieve_bottom_scrim"

/** Test tag for the body LazyColumn — exposes ScrollToIndex semantics for instrumented scrolling. */
internal const val SECTIONED_SIEVE_BODY_LAZYCOL_TAG = "sectioned_sieve_body_lazycol"

/**
 * `registry.D3` — Sectioned tickbox-list dialog with sticky action row.
 *
 * Custom `Dialog { … }` shell that satisfies both `registry.D3` activation criteria:
 * (a) the body's content count is library-derived (unbounded at design time — vertical
 *     overflow cannot be ruled out across all library sizes), and
 * (b) the action row (`Apply` + `Clear all`) must remain accessible regardless of scroll
 *     position.
 *
 * Stock `AlertDialog` is explicitly forbidden for this surface: its `confirmButton` /
 * `dismissButton` slots are not sticky relative to a bounded scrollable `text` slot —
 * they push off-screen once content exceeds available height. See `registry.D1` for
 * the AlertDialog mandate and `registry.D3` for this variant's activation criteria.
 *
 * ## Structure
 * ```
 * Dialog {
 *   Surface(auramiteBorder, MatteBlack, RoundedCornerShape(28.dp)) {
 *     Column {
 *       VoxDialogTitle(title)           // auramite title + 2.dp gap + lux underline
 *       Box(weight(1f)) {               // scrollable middle, bounded at 80% screen height
 *         LazyColumn { body }           // caller fills sections
 *         TopScrimOverlay               // always rendered — 18.dp depth
 *         BottomScrimOverlay            // conditional on canScrollForward — 18.dp depth
 *       }
 *       ActionRow(Apply, Clear all)     // sticky — never scrolls
 *     }
 *   }
 * }
 * ```
 *
 * ## Draft commit architecture (registry.D3)
 * The dialog hosts a **`workingDraft`** local to itself. The `body` lambda receives
 * `(draft: FilterState, onDraftChange: (FilterState) -> Unit)` parameters; tickbox toggles
 * inside section composables call `onDraftChange(newDraft)` to mutate `workingDraft`.
 * `Apply` commits the draft via `onApply(workingDraft)` and the caller dismisses the dialog.
 * `Clear all` resets `workingDraft` to an empty state (`FilterState()`). Dismissing without
 * Apply (back gesture, scrim tap) discards the draft — `onApply` is NOT called.
 *
 * ## Caller responsibilities
 * - **Section auto-hiding:** facet sections with ≤1 distinct value across the library should
 *   be omitted from the `body` lambda by the caller. The shell has no visibility into section
 *   content counts and does not auto-hide sections.
 * - **Section count in title:** `title` should be `"Filters · N"` where N is the active
 *   filter count derived from the **committed** `FilterState`, not the working draft.
 *
 * ## Scrim
 * - **Top scrim:** always rendered, 18.dp depth, gradient `MatteBlack.copy(alpha=0.85f) →
 *   Color.Transparent` top-to-bottom. Symmetric visual coherence below the lux underline.
 *   Sub-bucket sentinel per `registry.S1`: 18dp = mid-point of the 16-20dp spec window.
 * - **Bottom scrim:** conditional via `LazyListState.canScrollForward`.
 *   Gradient `Color.Transparent → MatteBlack.copy(alpha=0.85f)` bottom-to-top. Renders
 *   only when more content lies below the visible area; dissolves at scroll bottom to avoid
 *   false-affordance cue.
 *
 * @param title      Dialog title (e.g., `"Filters · 3"` or `"Filters"`).
 * @param onApply    Called with the committed draft when the user taps `Apply`.
 * @param onDismiss  Called when the user dismisses without Apply (back gesture or scrim tap).
 * @param draft      Initial draft state — caller MUST pass a stable reference (e.g., a
 *                   snapshot captured at dialog-open, not a live-Flow-collected value
 *                   from a parent recomposition). The shell uses `remember(draft)` and
 *                   will re-key `workingDraft` if `draft` changes, discarding in-flight
 *                   selections. Pattern: store `viewModel.dialogDraftState` and pass its
 *                   non-null value (which is set once at `openFilterDialog()` time).
 * @param body       Caller-supplied [LazyListScope] builder filling the scrollable middle.
 *                   The lambda receives the current `workingDraft` and an `onDraftChange`
 *                   callback to mutate it. Tickbox toggles in the body should call
 *                   `onDraftChange(newDraft)` to update the local working draft — the change
 *                   is visible within the dialog (live counts) but not committed until Apply.
 * @param modifier   Applied to the outer [Surface].
 */
@Composable
fun SectionedSieveDialog(
    title: String,
    draft: FilterState,
    onApply: (FilterState) -> Unit,
    onDismiss: () -> Unit,
    body: LazyListScope.(draft: FilterState, onDraftChange: (FilterState) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current

    // Working draft — local to the dialog. Mutated by tickbox toggles via the body lambda's
    // onDraftChange parameter; committed on Apply via onApply(workingDraft); reset on Clear all;
    // discarded on dismiss-without-Apply. Commit-on-Apply per registry.D3.
    //
    // Re-key safety: remember(draft) re-keys only when `draft` reference changes. Caller passes
    // a stable snapshot from viewModel.dialogDraftState (non-null only while dialog is open).
    // Background recompositions during the dialog's open lifetime do NOT change `draft` because
    // the snapshot is held by the ViewModel until closeFilterDialog() / applyFilter() is called
    // — both of which fire only at the moments dismissal is requested.
    // The re-key never fires on unrelated filterState mutations.
    var workingDraft by remember(draft) { mutableStateOf(draft) }

    val lazyListState = rememberLazyListState()

    // Max height: 80% of screen height. Leaves 20% visible (modal overlay cue) and scales
    // correctly across all VoxScreenClass buckets. The 480dp
    // hardcode from CleanupDuplicatesDialog.kt:62 is wrong for an unbounded-body D3 surface.
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val maxDialogHeightDp = (screenHeightDp * 0.80f).dp

    // Scrim depth: 18.dp sub-bucket sentinel — mid-point of 16-20dp spec window per registry.S1.
    // Perceptual constant: per-bucket variation produces no meaningful visual benefit.
    val scrimDepth = 18.dp // scrim depth — sub-bucket sentinel, 18dp mid-point of 16-20dp spec window per registry.S1

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(max = maxDialogHeightDp)
                // auramiteBorder corner radius (28.dp) matches Surface shape.
                // Mismatch would produce unterminated border at corners.
                .auramiteBorder(),
            color = MatteBlack,
            shape = RoundedCornerShape(28.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // 24.dp top inset: matches Material3 AlertDialog canonical title-top padding
                    // (registry.D1). registry.D3 rolls its own shell (custom Dialog instead of
                    // AlertDialog), so this padding must be applied explicitly to reproduce the
                    // same vertical rhythm as registry.D1 dialogs (DedupePromptDialog,
                    // CleanupDuplicatesDialog, etc.). Sub-bucket sentinel per registry.S1:
                    // Material3-spec parity is screen-class-independent.
                    .padding(top = 24.dp),
            ) {
                // ── Title + lux underline (VoxDialogTitle owns the 2.dp gap + underline)
                VoxDialogTitle(title)

                // ── Scrollable middle + scrim overlays
                Box(modifier = Modifier.weight(1f)) {
                    LazyColumn(
                        state = lazyListState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag(SECTIONED_SIEVE_BODY_LAZYCOL_TAG)
                            .lazyVerticalScrollbar(lazyListState),
                        content = { body(workingDraft) { workingDraft = it } },
                    )

                    // Top scrim — always rendered, symmetric visual coherence below lux underline.
                    // Gradient direction: MatteBlack at top fading to transparent below.
                    // testTag enables instrumented-test verification.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(scrimDepth)
                            .align(Alignment.TopCenter)
                            .testTag(SECTIONED_SIEVE_TOP_SCRIM_TAG)
                            .background(
                                Brush.verticalGradient(
                                    0f to MatteBlack.copy(alpha = 0.85f),
                                    1f to Color.Transparent,
                                )
                            ),
                    )

                    // Bottom scrim — conditional: only renders when more content is below.
                    // Activated via LazyListState.canScrollForward per Locked Ruling #14.
                    // Dissolves at scroll bottom to avoid false-affordance cue.
                    // testTag enables instrumented-test verification of the conditional branch.
                    if (lazyListState.canScrollForward) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(scrimDepth)
                                .align(Alignment.BottomCenter)
                                .testTag(SECTIONED_SIEVE_BOTTOM_SCRIM_TAG)
                                .background(
                                    Brush.verticalGradient(
                                        0f to Color.Transparent,
                                        1f to MatteBlack.copy(alpha = 0.85f),
                                    )
                                ),
                        )
                    }
                }

                // ── Sticky action row — does not scroll with content
                ActionRow(
                    applyLabel = "Apply",
                    clearLabel = "Clear all",
                    onApply = { onApply(workingDraft) },
                    onClear = { workingDraft = FilterState() },
                )
            }
        }
    }
}

/**
 * Apply + Clear all sticky action row for `registry.D3` dialogs.
 *
 * - `Apply` is primary emphasis — `WarmWhiteAccent` text, matches the tick color.
 * - `Clear all` is low-emphasis — `DimWhite` text, muted but legible.
 * - Both buttons carry 48dp touch target via `TextButton`'s built-in target sizing.
 * - Wording "Clear all" is locked per `registry.K1` Locked Ruling #12 — consistent
 *   with the dialog CTA and empty-state CTA. "Clear filters" is explicitly rejected.
 */
@Composable
private fun ActionRow(
    applyLabel: String,
    clearLabel: String,
    onApply: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = voxDims.spacerMd, vertical = voxDims.spacerSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Clear all — low-emphasis (leftmost; weight(1f) spacer pushes Apply to the right)
        TextButton(onClick = onClear) {
            Text(
                text = clearLabel,
                style = MaterialTheme.typography.labelLarge,
                color = DimWhite,
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        // Apply — primary emphasis (WarmWhiteAccent per registry.C1 primary-affordance token)
        TextButton(onClick = onApply) {
            Text(
                text = applyLabel,
                style = MaterialTheme.typography.labelLarge,
                color = WarmWhiteAccent,
            )
        }
    }
}

// lazyVerticalScrollbar is canonical at ui/components/VoxScrollbar.kt; the in-file call site
// resolves it via same-package visibility (both files are `ui.components`), so no explicit import is required.
