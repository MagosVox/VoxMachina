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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.dedup.CleanupPreview
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber

/**
 * Per-playlist Clean Up Duplicates preview dialog.
 *
 * Shows the user exactly what will be removed before they tap Apply, in one Keep/Remove list
 * with two kinds of item: a cross-copy group (keep the canonical copy, remove the others) and a
 * same-song repeat (keep the first copy, remove the later ones). Ghost (unavailable) entries are
 * never listed. Lawful under `library.L1` (a) — preview-then-Apply flow with explicit user consent.
 */
@Composable
fun CleanupDuplicatesDialog(
    preview: CleanupPreview,
    songsById: Map<Long, Song>,
    onApply: () -> Unit,
    onCancel: () -> Unit,
) {
    val totalRemoved = preview.removedEntryCount
    val hasWork = !preview.isEmpty
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Clean Up Duplicates") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!hasWork) {
                    Text(
                        "This playlist holds no cross-song duplicates.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = SoftWhite,
                    )
                } else {
                    Text(
                        "$totalRemoved entr${if (totalRemoved == 1) "y" else "ies"} would be removed.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = SoftWhite,
                    )
                    for (entry in preview.groups) {
                        val canonicalSong = songsById[entry.canonicalSongId]
                        Column {
                            Text(
                                "Keep: ${canonicalSong?.title ?: "(songId ${entry.canonicalSongId})"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = WarmWhiteAccent,
                            )
                            for (rid in entry.removeIds) {
                                val s = songsById[rid]
                                val tail = s?.fileName?.ifBlank { s.uri.substringAfterLast('/') }
                                    ?: "(songId $rid)"
                                Text(
                                    "Remove: $tail",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WarningAmber,
                                )
                            }
                        }
                    }
                    for (repeat in preview.repeats) {
                        val song = songsById[repeat.songId]
                        Column {
                            Text(
                                "Keep: ${song?.title ?: "(songId ${repeat.songId})"} (first copy)",
                                style = MaterialTheme.typography.bodySmall,
                                color = WarmWhiteAccent,
                            )
                            Text(
                                "Remove: ${repeat.extraCopies} later cop${if (repeat.extraCopies == 1) "y" else "ies"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = WarningAmber,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (hasWork) {
                TextButton(onClick = onApply) {
                    Text("Apply", color = WarningAmber)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel", color = SoftWhite)
            }
        },
    )
}
