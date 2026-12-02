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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel

/**
 * Add-time dedup prompt.
 *
 * Three-action dialog presented when the candidate songIds overlap with
 * existing playlist entries (existing-entry overlap), with each other
 * (intra-batch overlap), or both. Default action is **Cancel** —
 * `library.L1` forbids silent persistence without explicit user consent.
 *
 * Copy templates:
 *  - `IntraBatch` only — *"This batch contains duplicates of the same song"*
 *  - `ExistingEntry` only — *"Playlist 'Foo' already contains a copy of this song"*
 *  - both — combined message acknowledging both overlap sources.
 *
 * Three actions:
 *  - [PlaybackViewModel.DedupePromptDecision.SkipDuplicates] — keep one
 *    canonical per duplicate group + all unique candidates.
 *  - [PlaybackViewModel.DedupePromptDecision.AddAllAnyway] — persist all
 *    candidates verbatim (lawful under `library.L1` (a) — explicit consent).
 *  - [PlaybackViewModel.DedupePromptDecision.Cancel] — no-op (default).
 */
@Composable
fun DedupePromptDialog(
    payload: PlaybackViewModel.DedupePromptPayload,
    onDecision: (PlaybackViewModel.DedupePromptDecision) -> Unit,
) {
    val intraBatch = PlaybackViewModel.DedupOverlapKind.IntraBatch in payload.overlapKinds
    val existing = PlaybackViewModel.DedupOverlapKind.ExistingEntry in payload.overlapKinds

    val message = buildString {
        when {
            intraBatch && existing -> {
                append("This batch contains duplicates of the same song")
                if (payload.playlistName.isNotEmpty()) {
                    append(", and playlist '${payload.playlistName}' already contains a copy of one or more.")
                } else {
                    append('.')
                }
            }
            existing -> append("Playlist '${payload.playlistName}' already contains a copy of this song.")
            intraBatch -> append("This batch contains duplicates of the same song.")
            else -> append("Duplicates detected.")
        }
    }

    AlertDialog(
        onDismissRequest = { onDecision(PlaybackViewModel.DedupePromptDecision.Cancel) },
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Duplicates detected") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp())) {
                Text(message, style = MaterialTheme.typography.bodyMedium, color = SoftWhite)
                val totalDup = payload.duplicateIds.size
                val noun = if (totalDup == 1) "duplicate" else "duplicates"
                Text(
                    "$totalDup $noun · ${payload.uniqueIds.size} unique",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp())) {
                TextButton(onClick = { onDecision(PlaybackViewModel.DedupePromptDecision.SkipDuplicates) }) {
                    Text("Skip Duplicates", color = WarmWhiteAccent)
                }
                TextButton(onClick = { onDecision(PlaybackViewModel.DedupePromptDecision.AddAllAnyway) }) {
                    Text("Add All Anyway", color = WarningAmber)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onDecision(PlaybackViewModel.DedupePromptDecision.Cancel) }) {
                Text("Cancel", color = SoftWhite)
            }
        },
    )
}

private fun Int.dp(): androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp(toFloat())
