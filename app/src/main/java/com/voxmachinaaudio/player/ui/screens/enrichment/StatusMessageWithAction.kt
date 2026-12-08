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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
 * A list-row status message with its action beneath it, both start-aligned:
 * the message (which may wrap) over a separate button whose label begins at the
 * message's start edge, whatever the label's width.
 *
 * The action is a start-aligned clickable box with [Role.Button] semantics and
 * the Material minimum touch size, rather than a `TextButton`, which centres a
 * narrow label inside its minimum width.
 *
 * @param message the status text, shown in the soft-white label style.
 * @param actionLabel the action's text, shown on one line in the accent colour.
 * @param onAction invoked when the action is tapped.
 */
@Composable
internal fun StatusMessageWithAction(message: String, actionLabel: String, onAction: () -> Unit) {
    Column {
        Text(message, style = MaterialTheme.typography.labelSmall, color = SoftWhite)
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clickable(role = Role.Button, onClick = onAction),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(actionLabel, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}
