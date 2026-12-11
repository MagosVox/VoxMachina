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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.SummaryEntry
import com.voxmachinaaudio.player.ui.viewmodel.TransferSummaryText
import com.voxmachinaaudio.player.ui.viewmodel.TransferSummaryTexts

/**
 * The one summary dialog of a finished Playlists-tab transfer — an export run, an import run, a
 * refused or stopped run, or a picker that could not open. It
 * renders [text], the pure [TransferSummaryTexts.of] projection of the ViewModel's `Done` state, and
 * holds no logic of its own.
 *
 * Shell per `registry.D1`: `AlertDialog`, `MatteBlack`, `auramiteBorder`, [VoxDialogTitle]. One
 * confirm button: `registry.D3` does not apply, because the `AlertDialog` confirm slot is already
 * sticky below a scrolling body. House analog: [CleanupDuplicatesDialog] (a scrolling report with
 * one acknowledging action). Dismissing the dialog by any route is the same acknowledgement as the
 * button — [onConfirm].
 */
@Composable
fun TransferSummaryDialog(
    text: TransferSummaryText,
    onConfirm: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    AlertDialog(
        onDismissRequest = onConfirm,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(text.title) },
        text = {
            // registry.L11: the rows grow with the playlists or files of the run — unbounded in
            // practice — so the body scrolls inside a bounded height, as CleanupDuplicatesDialog.kt:62.
            Column(
                modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
            ) {
                Text(
                    text = text.headline,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite,
                )
                // The retry note is read WITH the headline, so it sits directly beneath it, not at the foot.
                text.headlineNote?.let {
                    Text(text = it, style = MaterialTheme.typography.bodySmall, color = DimWhite)
                }
                text.destination?.let {
                    Text(text = it, style = MaterialTheme.typography.bodySmall, color = DimWhite)
                }
                text.entries.forEach { entry -> SummaryEntryBlock(entry) }
                text.notes.forEach { note ->
                    Text(text = note, style = MaterialTheme.typography.bodySmall, color = DimWhite)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(TransferSummaryTexts.CONFIRM_LABEL, color = WarmWhiteAccent)
            }
        },
    )
}

@Composable
private fun SummaryEntryBlock(entry: SummaryEntry) {
    Column(modifier = Modifier.padding(vertical = LocalVoxDimensions.current.spacerXs / 2)) {
        Text(
            text = entry.lead,
            style = MaterialTheme.typography.bodyMedium,
            color = if (entry.failed) WarningAmber else SoftWhite,
        )
        entry.details.forEach { detail ->
            Text(text = detail, style = MaterialTheme.typography.bodySmall, color = DimWhite)
        }
    }
}
