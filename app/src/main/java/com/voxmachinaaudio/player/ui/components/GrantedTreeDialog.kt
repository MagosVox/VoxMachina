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

import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxScreenClass

/**
 * Grant prompt dialog.
 *
 * Replaces the previous full-screen `GrantTreeScreen` splash with the
 * canonical Vox dialog form (AlertDialog + auramiteBorder + VoxDialogTitle +
 * MatteBlack container). Hosts the SAF `OpenDocumentTree` picker via
 * [rememberGrantedTreeLauncher]; on grant success invokes [onGranted] with
 * `(uri, displayName, authority)` so the caller (typically a ViewModel) can
 * persist the [com.voxmachinaaudio.player.data.db.LibraryRootEntity] row
 * on a lifecycle-scoped coroutine that survives dialog dismissal mid-flight.
 *
 * The DAO write happens in the caller's viewModelScope via the
 * [onGranted] 3-arg callback; launcher choreography is shared with
 * [com.voxmachinaaudio.player.ui.screens.LibraryRootsScreen] via
 * [rememberGrantedTreeLauncher].
 *
 * Reference precedent: [StoragePermissionGateDialog].
 */
@Composable
fun GrantedTreeDialog(
    onGranted: (uri: String, displayName: String, authority: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val dims = LocalVoxDimensions.current
    val maxWidth = when (dims.screenClass) {
        VoxScreenClass.Compact -> 288.dp
        VoxScreenClass.Regular -> 480.dp
        // XLarge/XXLarge fall through to the Large
        // value — this dialog has no tablet-pane treatment; the fallback keeps Large sizing rather than erroring.
        VoxScreenClass.Large, VoxScreenClass.XLarge, VoxScreenClass.XXLarge -> 600.dp
    }

    val launchPicker = rememberGrantedTreeLauncher(onGranted = onGranted)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier
            .auramiteBorder()
            .widthIn(max = maxWidth),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { VoxDialogTitle(GrantedTreeStrings.DIALOG_TITLE) },
        text = {
            Text(
                text = GrantedTreeStrings.ONBOARDING_BODY,
                style = MaterialTheme.typography.bodyMedium,
                color = SoftWhite,
            )
        },
        confirmButton = {
            TextButton(onClick = launchPicker) {
                Text(GrantedTreeStrings.CTA_GRANT, color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(GrantedTreeStrings.CTA_DISMISS, color = DimWhite)
            }
        },
    )
}
