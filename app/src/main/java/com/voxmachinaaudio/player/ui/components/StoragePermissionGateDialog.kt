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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel

/**
 * Permission gate dialog.
 *
 * Two states driven by [PlaybackViewModel.PermissionGateState]:
 *  - [PlaybackViewModel.PermissionGateState.NeedsPermissions]: primary gate dialog enumerating
 *    missing permissions with rationale, "Grant Required Permissions" CTA + "Cancel".
 *  - [PlaybackViewModel.PermissionGateState.StillMissing]: second-state dismiss dialog
 *    ("Storage access is still missing. Library will not be updated.") with "OK" only.
 *
 * Styled per Vox dialog canon:
 *  - Material3 AlertDialog with [DialogProperties(usePlatformDefaultWidth = false)]
 *  - [VoxDialogTitle] for heading
 *  - [Modifier.auramiteBorder()] + containerColor = MatteBlack
 *  - Per-[VoxScreenClass] width clamps (Compact = device width − 32dp; Regular = 480dp; Large = 600dp)
 *  - No Snackbar (Vox has no SnackbarHost; refusal feedback via Toast at call site)
 *
 * Reference precedents: [DedupePromptDialog] (multi-item body layout), SANCTUM OF THE SIGNAL
 * (AlertDialog with MatteBlack + auramiteBorder + VoxDialogTitle + "Understood" confirm pattern).
 *
 * Dialog mutual-exclusion: the Settings-path confirmation dialog ("Reconsecrate the archives")
 * is dismissed BEFORE [onGrantPermissions] is invoked at the call site, so this dialog is never
 * overlapping with the confirmation dialog (single-dialog-visible invariant).
 */
@Composable
fun StoragePermissionGateDialog(
    state: PlaybackViewModel.PermissionGateState,
    onGrantPermissions: () -> Unit,
    onCancel: () -> Unit,
    onDismissStillMissing: () -> Unit,
) {
    val dims = LocalVoxDimensions.current
    val maxWidth: androidx.compose.ui.unit.Dp = when (dims.screenClass) {
        VoxScreenClass.Compact -> (dims.horizontalPadding * 2).let {
            // Compact = device width minus 32dp inset. We don't have exact device width here;
            // use 320dp as the Compact reference (widthDp < 360) minus the 32dp inset = 288dp.
            // This is a conservative clamp — real Compact devices are 320–359dp wide.
            288.dp
        }
        VoxScreenClass.Regular -> 480.dp
        // XLarge/XXLarge fall through to the Large
        // value; this dialog has no tablet-pane treatment, and the fallback keeps the Large sizing
        // rather than erroring.
        VoxScreenClass.Large, VoxScreenClass.XLarge, VoxScreenClass.XXLarge -> 600.dp
    }

    when (state) {
        is PlaybackViewModel.PermissionGateState.NeedsPermissions -> {
            AlertDialog(
                onDismissRequest = onCancel,
                containerColor = MatteBlack,
                modifier = Modifier
                    .auramiteBorder()
                    .widthIn(max = maxWidth),
                properties = DialogProperties(usePlatformDefaultWidth = false),
                title = { VoxDialogTitle("THE RITE IS BARRED") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "The Engine cannot witness what the operating system withholds. " +
                                "To walk the storage volumes and gather the archives, these grants are required:",
                            style = MaterialTheme.typography.bodyMedium,
                            color = SoftWhite,
                        )
                        // One line per missing permission — cascade list visualization.
                        // Column + spacedBy(8.dp) + bodyMedium + SoftWhite per spec.
                        // Cite DedupePromptDialog.kt:86-95 precedent.
                        state.missing.forEach { permission ->
                            Text(
                                permissionRationale(permission),
                                style = MaterialTheme.typography.bodyMedium,
                                color = DimWhite,
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onGrantPermissions) {
                        Text("Open the Way", color = WarmWhiteAccent)
                    }
                },
                dismissButton = {
                    TextButton(onClick = onCancel) {
                        Text("Refuse", color = DimWhite)
                    }
                },
            )
        }
        is PlaybackViewModel.PermissionGateState.StillMissing -> {
            AlertDialog(
                onDismissRequest = onDismissStillMissing,
                containerColor = MatteBlack,
                modifier = Modifier
                    .auramiteBorder()
                    .widthIn(max = maxWidth),
                properties = DialogProperties(usePlatformDefaultWidth = false),
                title = { VoxDialogTitle("THE RITE IS BARRED") },
                text = {
                    Text(
                        "The way remains barred. The archives are unwitnessed.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = SoftWhite,
                    )
                },
                confirmButton = {
                    // "So be it" pattern per SANCTUM OF THE SIGNAL.
                    TextButton(onClick = onDismissStillMissing) {
                        Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                            Text("So be it", color = WarmWhiteAccent)
                            androidx.compose.material3.HorizontalDivider(
                                color = WarmWhiteAccent.copy(alpha = 0.4f),
                                thickness = 0.5.dp,
                                modifier = Modifier.widthIn(max = 80.dp),
                            )
                        }
                    }
                },
            )
        }
        else -> { /* Idle — nothing rendered */ }
    }
}

/** One-line rationale for each missing permission, shown in the cascade list. */
private fun permissionRationale(permission: PlaybackViewModel.RequiredPermission): String =
    when (permission) {
        PlaybackViewModel.RequiredPermission.READ_EXTERNAL_STORAGE ->
            "READ EXTERNAL STORAGE — that the volumes may be traversed."
        PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO ->
            "READ MEDIA AUDIO — that the system index may be consulted."
    }
