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

package com.voxmachinaaudio.player.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Advanced Diagnostics + Artificer's Annex rows. [SettingsScreen] calls this
 * section LAST in the landscape RIGHT (ancillary) pane; see the comment on the
 * Advanced Diagnostics row below for the placement rationale itself.
 */
@Composable
internal fun SettingsAdvancedToolsSection(
    onAdvancedDiagnosticsTap: () -> Unit,
    onArtificersAnnexTap: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current

    // Advanced Diagnostics — a working tool (live engine state, fidelity,
    // hardware truth), not an "about the app" entry. It sits with the Artificer's
    // Annex in the landscape RIGHT (ancillary) pane, not beside OUTPUT's fidelity
    // controls in the LEFT pane — a working tool is not the same axis as
    // "fidelity-adjacent," and the ancillary pane is where the Engine's other
    // working tools (Library management, Display, Scrobbling) live.
    // Portrait order is unaffected (single column, this section still renders in
    // its tail position). Pattern-matches Refresh Library compound row:
    // MICS + clickable on the wrapping Column so the
    // title+subtitle compound unit is the tap target, with the natural ~42dp height
    // floored to 48dp by MICS (no padding(vertical=8.dp) drift).
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onAdvancedDiagnosticsTap)
            .minimumInteractiveComponentSize(),
    ) {
        Text(
            "Advanced Diagnostics",
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
        )
        Text(
            "Bear witness to the Engine's runtime truth.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    // The Artificer's Annex — power-user tinkering bench beside Advanced Diagnostics.
    // Same row pattern as Advanced Diagnostics.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onArtificersAnnexTap)
            .minimumInteractiveComponentSize(),
    ) {
        Text(
            "The Artificer's Annex",
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
        )
        Text(
            "Tune the Engine's low-level transport parameters.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))
}
