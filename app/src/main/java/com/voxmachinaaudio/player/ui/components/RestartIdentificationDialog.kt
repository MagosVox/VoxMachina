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

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarningAmber

/**
 * Confirm-gate for a per-spoke "Restart Identification" reset.
 *
 * **Reuses the canonical `AlertDialog` + [Modifier.auramiteBorder] +
 * [VoxDialogTitle] + WarningAmber-confirm/SoftWhite-cancel `TextButton` pair
 * shape [CleanupDuplicatesDialog] already establishes for a destructive
 * bulk-action confirm**
 * — a NEW composable, not a reuse of that dialog itself,
 * because its body is duplicate-cleanup-specific (a per-group keep/remove
 * preview list), sharing nothing with this dialog's single-sentence body
 * beyond the outer shape.
 *
 * **Source-agnostic — one shared composable for both spokes, no [body]
 * parameter.** The confirm copy names no source (the "clears past match
 * results / review progress... applied tags and revert history are kept"
 * framing is equally true of the AcoustID and Discogs legs); the
 * leg-specific "what does a restart actually re-run" detail lives instead in
 * each spoke's own explanatory line UNDER its "Restart Identification" pill
 * (`AcoustIdSettingsScreen`/`DiscogsSettingsScreen`, NOT this dialog) — so
 * this composable takes only the two dispatch callbacks plus [scopeCount],
 * mirroring [CleanupDuplicatesDialog]'s own "title/body literals live in the
 * composable, only the callbacks (and a scope count) are parameters" shape
 * for its own non-empty-preview branch.
 *
 * **Disclosure + scope count.** The body names the two cleared things explicitly (past match results;
 * review progress) and states plainly that an already-reviewed song RESURFACES in the queue, rather than leaving
 * the listener to discover it only after confirming. Both are real consequences of
 * the underlying restart (`EnrichmentIdentificationRestart`/
 * `DiscogsIdentificationRestart` re-admit every non-attested pending row,
 * `reviewedAtMs` included).
 *
 * @param scopeCount the number of songs this restart will re-check, read
 *   fresh at pill-tap time
 *   ([com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.countEligibleForRestart]/
 *   [com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentDao.countEligibleForRestart])
 *   — always non-null by the time this dialog is shown (the footer awaits
 *   the count before setting its own `showRestartConfirm` state), so no
 *   loading/placeholder branch is needed here.
 */
@Composable
fun RestartIdentificationDialog(
    scopeCount: Int,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Restart identification?") },
        text = {
            Text(
                "This clears your past match results and review progress for " +
                    scopeText(scopeCount) +
                    " — songs you have already reviewed will reappear for review. " +
                    "Your applied tags and revert history are kept.",
                style = MaterialTheme.typography.bodyMedium,
                color = SoftWhite,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Restart", color = WarningAmber)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel", color = SoftWhite)
            }
        },
    )
}

/**
 * [RestartIdentificationDialog]'s own scope-count phrasing — a plain-English
 * count when it's small enough to be meaningful ("12 songs"), falling back
 * to "your whole library on this source" at zero (an empty pending pool is
 * not a useful number to show — see this function's own KDoc reasoning
 * below) or when the count is otherwise not a helpful signal.
 *
 * `scopeCount == 0` reads as "your whole library on this source" rather
 * than "0 songs" — a zero-row pending pool most often means every song for
 * this leg has already resolved to a terminal, reviewed state (or none has
 * ever been admitted yet), NOT that a restart has nothing to do: admission
 * itself re-derives fresh candidates from the full library the moment the
 * pipeline re-runs, so "0 songs will be re-checked" would be actively
 * misleading about what a restart is about to do.
 */
internal fun scopeText(scopeCount: Int): String =
    if (scopeCount > 0) "$scopeCount song${if (scopeCount == 1) "" else "s"}" else "your whole library on this source"
