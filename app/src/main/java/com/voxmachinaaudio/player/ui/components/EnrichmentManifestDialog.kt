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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxScreenClass

/**
 * Bulk-accept manifest dialog.
 *
 * `registry.D3` sectioned-scrollable-body + sticky-action-row shell — NOT
 * the bounded `registry.D1` `AlertDialog` — because the body is
 * library-unbounded (a tier's song count is runtime data) and the action
 * row must stay reachable regardless of scroll position (both `registry.D3`
 * activation criteria). Mirrors `CleanupDuplicatesDialog`'s named-entries
 * convention for the songs a conflict-field accept would overwrite (name the
 * conflicting songs, don't just count).
 *
 * **The `registry.D3` structural form,
 * for real.** Bounding only the INNER `LazyColumn` to a
 * flat `heightIn(max = 420.dp)` inside an otherwise unbounded outer
 * `Column` — on Compact-Short + a large system font + a conflict-heavy
 * batch (many named songs), the sticky Apply/Cancel row is pushed OFF the
 * bottom of the screen (the outer `Column` simply grew past the viewport;
 * `Dialog`'s own default `usePlatformDefaultWidth = true` sizing does not
 * clamp content height). The fix is bounding the OUTER container to a
 * screen-relative cap (`Modifier.fillMaxHeight(0.85f)`, with
 * `DialogProperties(usePlatformDefaultWidth = false)` so that cap is
 * actually honored — the platform default width/height wrapping otherwise
 * measures the dialog at its unconstrained content size first) and putting
 * ONLY the scrollable list in `Box(Modifier.weight(1f))`; the title and the
 * action row are fixed-height `Column` siblings above/below that `Box`, so
 * the action row can never scroll off-screen regardless of body length —
 * the exact `registry.D3` contract ("the action row cannot be allowed to
 * scroll off-screen").
 *
 * **Wired.**
 * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen]'s
 * own "Apply to all shown" trigger opens this dialog; its `onApply`
 * dispatches [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.acceptTier]
 * for the currently tier-filtered set.
 *
 * **Mode-aware confirm copy.** [isOverwrite] forks both [EnrichmentReviewCopy.manifestBody]'s
 * second sentence and [conflictSongTitles]' own section header
 * ([EnrichmentReviewCopy.manifestConflictListHeader]) — see
 * [EnrichmentReviewCopy.manifestBody]'s own KDoc for the full honesty
 * rationale. Defaults `false` (the safe/heads-up framing) — a caller must
 * affirmatively prove its dispatch overwrites to get the "replace" wording.
 *
 * **[isWeakTier] — tier-aware apply friction.** Follows the SAME
 * copy-fork precedent [isOverwrite] set — a boolean param threaded straight
 * to [EnrichmentReviewCopy.manifestBody], never a second dialog. `true`
 * (a bulk sweep scoped to Discogs' own WEAK confidence tier) appends a
 * low-confidence caveat to the body; defaults `false`.
 *
 * **Tablet-width fold.** At
 * `XLarge`/`XXLarge` screen classes the outer `Column`'s `fillMaxWidth(0.92f)`
 * alone renders this dialog near-full-bleed (~1178dp at 1280dp) — so on that
 * path the fraction is replaced (via `.then(if (isTablet) …)`) by a fixed
 * `width(600.dp)` chrome ceiling, reusing
 * [com.voxmachinaaudio.player.ui.components.GrantedTreeDialog]'s own 600dp
 * value at a deliberately narrower threshold (tablet-only, not that dialog's
 * `Large`+). Below `XLarge` the `.then` keeps the ordinary `fillMaxWidth(0.92f)`
 * fraction — phone/portrait rendering is unchanged by this fold.
 * On-device proof that the ceiling engages at 1280 (content measured exactly
 * 600.0dp) and is a no-op on the phone path lives in
 * [com.voxmachinaaudio.player.ui.components.EnrichmentManifestDialogWidthCapTest]
 * (the screenshot-preview harness cannot exercise it — a `Dialog{}` window does
 * not inherit a preview's provided `LocalVoxDimensions` under layoutlib).
 * Unlike [GrantedTreeDialog]'s SOFT `widthIn(max = 600.dp)` cap, this path
 * uses a fixed `width(600.dp)` so the dialog is exactly centered at the
 * flagship tablet target (1280dp → 600dp centered). The one accepted
 * cosmetic residual: on a rare ~600dp-wide XLarge canvas (a small/foldable
 * landscape) the fixed width leaves no scrim margin (edge-to-edge); the
 * flagship 1280 target and all wider tablet canvases are unaffected.
 */
internal const val ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG = "enrichment_manifest_dialog_content"

@Composable
fun EnrichmentManifestDialog(
    songCount: Int,
    fieldCount: Int,
    conflictSongTitles: List<String>,
    onApply: () -> Unit,
    onCancel: () -> Unit,
    isOverwrite: Boolean = false,
    isWeakTier: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    val isTablet = voxDims.screenClass == VoxScreenClass.XLarge ||
        voxDims.screenClass == VoxScreenClass.XXLarge
    Dialog(
        onDismissRequest = onCancel,
        // usePlatformDefaultWidth = false is REQUIRED for fillMaxHeight/
        // fillMaxWidth below to actually clamp against the screen — the
        // platform default sizing measures the dialog at its unconstrained
        // content size first, which is precisely the bug this fold fixes
        // (class KDoc).
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .testTag(ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG)
                // Tablet (XLarge/XXLarge): fixed 600dp chrome ceiling — reuses
                // GrantedTreeDialog.kt:66's 600.dp value at a deliberately narrower
                // threshold (XLarge+ only, not that dialog's Large+). Phone/portrait:
                // the ordinary 0.92 width fraction, byte-identical to before this fold.
                .then(if (isTablet) Modifier.width(600.dp) else Modifier.fillMaxWidth(0.92f))
                .fillMaxHeight(0.85f)
                .background(MatteBlack, RoundedCornerShape(28.dp))
                .auramiteBorder()
                .padding(voxDims.spacerMd),
        ) {
            VoxDialogTitle(EnrichmentReviewCopy.manifestTitle(songCount))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // The ONLY scrollable region — bounded by the outer Column's own
            // fillMaxHeight(0.85f) cap via weight(1f), never by a flat dp
            // literal. The title above and the action row below are
            // fixed-height siblings, so they can never be pushed off-screen
            // by body length (registry.D3 contract).
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
                ) {
                    item {
                        Text(
                            text = EnrichmentReviewCopy.manifestBody(fieldCount, songCount, conflictSongTitles.size, isOverwrite, isWeakTier),
                            style = MaterialTheme.typography.bodyMedium,
                            color = SoftWhite,
                        )
                    }
                    item {
                        // Reversibility note
                        // for this destructive-adjacent bulk write (every
                        // accept it dispatches is undoable from Recent
                        // Updates).
                        Text(
                            text = EnrichmentReviewCopy.MANIFEST_REVERSIBILITY_NOTE,
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite,
                        )
                    }
                    if (conflictSongTitles.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(voxDims.spacerXs))
                            Text(
                                text = EnrichmentReviewCopy.manifestConflictListHeader(isOverwrite),
                                style = MaterialTheme.typography.labelMedium,
                                color = DimWhite,
                            )
                        }
                        items(conflictSongTitles) { title ->
                            Text(
                                text = "• $title",
                                style = MaterialTheme.typography.bodySmall,
                                color = DimWhite,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onCancel) {
                    Text(EnrichmentReviewCopy.MANIFEST_CANCEL, color = SoftWhite)
                }
                TextButton(onClick = onApply) {
                    Text(EnrichmentReviewCopy.MANIFEST_APPLY, color = WarmWhiteAccent)
                }
            }
        }
    }
}
