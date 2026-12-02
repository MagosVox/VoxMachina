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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.rooted.RootedDisplayPath
import com.voxmachinaaudio.player.data.rooted.RootedPickerModel
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.theme.voxSwitchColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts

/**
 * The refusal text a create (or any rooted edit) result shows inline, or null when the result is a success.
 * One pure mapping, so the create dialog and the tests agree on which result says what.
 */
internal fun rootedCreateRefusal(result: RootedScrollResult): String? =
    // NotFound cannot answer a create; it, StoreFailed and the edit-only successes all read as "nothing was created".
    RootedScrollTexts.refusalOf(result, forCreate = true)

/**
 * The count the create dialog shows beside its switch: null (blank) while the library cannot be read as settled
 * (I4: no "0" and no warning over an unread or rebuilding library), else the live count for the switch's state.
 */
internal fun rootedLiveCount(
    settled: Boolean,
    node: FolderNode?,
    counts: Map<String, Int>,
    includeSubfolders: Boolean,
): Int? = if (settled) RootedPickerModel.liveCount(node, counts, includeSubfolders) else null

/**
 * The name the create dialog starts with: the folder's own listener-facing name, made free among the folder
 * playlists' [existingNames] ("Rock", else "Rock (2)", ...). One pure function, so the dialog and its test agree.
 */
internal fun rootedCreateInitialName(folder: String, removableCount: Int, existingNames: Set<String>): String =
    RootedPickerModel.freeName(RootedDisplayPath.leafName(folder, removableCount), existingNames)

/**
 * "New Playlist From Folder": the shared create-dialog shell
 * ([CreatePlaylistDialog], registry.D1) with the chosen [folder], an Include subfolders switch (default ON), a
 * live count and the one line that says the playlist follows the folder.
 *
 * It only RENDERS: the name, the switch and the wait (inert, indicator, refusal) are [flow]'s, hoisted above the
 * Playlists host swap, and the create runs in the flow's own scope ([RootedFlowState.submitCreate]), so a
 * portrait/landscape swap mid-create neither cancels it nor resets the dialog. Create hands the name, the folder
 * and the switch to [onCreate] and WAITS for its typed result: the dialog goes inert at once, shows an
 * indicator in place of the Create label only if the wait passes about 400 ms, and closes only on
 * [RootedScrollResult.Created] (the flow then raises the one-shot that opens the new playlist). A refusal
 * (`NameTaken`, `InvalidName`, `StoreFailed`) is shown inline, the inputs kept, and the dialog stays.
 *
 * The name starts as [rootedCreateInitialName]. The count is blank while [settled] is false, and the
 * zero-count warning appears only when settled. Create stays enabled in both cases.
 */
@Composable
fun RootedCreateDialog(
    folder: String,
    tree: List<FolderNode>,
    settled: Boolean,
    existingNames: Set<String>,
    removableCount: Int,
    flow: RootedFlowState,
    onCreate: suspend (name: String, folder: String, includeSubfolders: Boolean) -> RootedScrollResult,
) {
    val counts = remember(tree) { RootedPickerModel.recursiveCounts(tree) }
    val node = remember(tree, folder) { RootedPickerModel.findNode(tree, folder) }
    val includeSubfolders = flow.includeSubfolders
    val count = rootedLiveCount(settled, node, counts, includeSubfolders)
    val initialName = remember(folder, removableCount, existingNames) {
        rootedCreateInitialName(folder, removableCount, existingNames)
    }

    CreatePlaylistDialog(
        existingNames = existingNames,
        onConfirm = { name -> flow.submitCreate(name, folder, onCreate) },
        onDismiss = flow::dismissCreate,
        title = RootedScrollTexts.CREATE_TITLE,
        duplicateText = RootedScrollTexts.NAME_TAKEN,
        controlledName = flow.createName ?: initialName,
        onNameChange = flow::editName,
        inert = flow.create.busy,
        confirmBusy = flow.create.showIndicator,
        errorText = flow.create.refusal,
        extraContent = {
            RootedCreateBody(
                path = RootedDisplayPath.display(folder, removableCount),
                includeSubfolders = includeSubfolders,
                onIncludeSubfolders = flow::switchSubfolders,
                enabled = !flow.create.busy,
                count = count,
            )
        },
    )
}

/**
 * The create dialog's body under the name field: the folder, the Include subfolders row, the live count (blank when
 * [count] is null) with its zero-count warning, and the one line that says the playlist follows the folder.
 * Internal so the screenshot previews can render it inline (a dialog window is not captured). The shell
 * [CreatePlaylistDialog] around it (its title, name field and buttons) has NO golden of its own: a dialog window
 * is not captured, so the shell is attested by the JVM tests of its decisions ([createNameVerdict]) and by the
 * device leg, not by a screenshot.
 */
@Composable
internal fun ColumnScope.RootedCreateBody(
    path: String,
    includeSubfolders: Boolean,
    onIncludeSubfolders: (Boolean) -> Unit,
    enabled: Boolean,
    count: Int?,
) {
    val voxDims = LocalVoxDimensions.current
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    // The folder: the listener-facing path (volume label, then the segments), wrapping and never cut.
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = Icons.Outlined.Folder,
            contentDescription = RootedScrollTexts.FOLDER_A11Y,
            tint = DimWhite,
            modifier = Modifier.padding(top = 2.dp).size(voxDims.glyphSm),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = path,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            modifier = Modifier.weight(1f),
        )
    }
    // The switch row is one toggleable target (48dp at least), the label and the switch read as one control.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = includeSubfolders,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onIncludeSubfolders,
            )
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = RootedScrollTexts.INCLUDE_SUBFOLDERS,
            style = MaterialTheme.typography.bodyMedium,
            color = SoftWhite,
            modifier = Modifier.weight(1f).padding(end = voxDims.spacerSm),
        )
        Switch(checked = includeSubfolders, onCheckedChange = null, enabled = enabled, colors = voxSwitchColors())
    }
    if (count == null) {
        // Not settled: a blank of one line holds the slot (no "0", no warning).
        Text(
            text = PENDING_BLANK,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            modifier = Modifier.clearAndSetSemantics {},
        )
    } else {
        Text(
            text = RootedScrollTexts.liveCount(count),
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
        if (count == 0) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = WarningAmber,
                    modifier = Modifier.padding(top = 2.dp).size(voxDims.glyphSm),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = RootedScrollTexts.zeroCountWarning(includeSubfolders),
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    Text(
        text = RootedScrollTexts.LIVE_PROMISE,
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
}
