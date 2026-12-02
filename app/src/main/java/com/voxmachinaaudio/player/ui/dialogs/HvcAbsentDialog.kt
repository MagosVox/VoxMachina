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

package com.voxmachinaaudio.player.ui.dialogs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
 * Attach-contextual dialog for HVC-absent DACs.
 *
 * Fires on every attach of an HVC-absent DAC — no persistence-gated suppression,
 * no once-per-identity cadence. "HVC-absent" covers both:
 * - Descriptor-absent: no Feature Unit found on the playback path.
 * - Descriptor-present-but-degenerate: FU found but structural validation failed
 *   (wMIN == 0x8000 with no usable range above silence, inverted polarity, non-linear
 *   range à la DragonFly, etc.).
 *
 * Both cohorts receive the same dialog. The listener does not need to know which
 * sub-case applies — only that hardware volume is unavailable on this device.
 *
 * **Shell (registry.D1):** AlertDialog + [auramiteBorder] + [VoxDialogTitle].
 * Matches the existing canonical pattern from MainActivity.
 *
 * **Fire condition:** caller is responsible for determining
 * when to show the dialog. Typically: on USB attach event when [hvcPresent] is false.
 * No DataStore read may gate emission.
 *
 * @param onDismiss       Called when the listener taps "Understood" — dialog dismissed.
 * @param onEnableDvc     Called when the listener taps "Enable Digital Volume" — the
 *                        primary inline remedy action. Caller should enable DVC and dismiss.
 */
@Composable
public fun HvcAbsentDialog(
    onDismiss: () -> Unit,
    onEnableDvc: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = {},
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("OUTPUT AT UNITY") },
        text = {
            Text(
                text = "This DAC does not expose hardware volume control. " +
                    "The Engine is delivering the signal at full level.\n\n" +
                    "To attenuate with the volume buttons, enable Digital Volume in Settings. " +
                    "The Fidelity Badge will show an attenuation indicator when Digital Volume " +
                    "is active. On DSD sources, Digital Volume converts the signal to PCM for " +
                    "processing.\n\n" +
                    "If an analog pot or separate amplifier is downstream, " +
                    "you can dismiss and adjust there instead.",
                color = SoftWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onEnableDvc) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Enable Digital Volume", color = WarmWhiteAccent)
                    HorizontalDivider(
                        color = WarmWhiteAccent.copy(alpha = 0.4f),
                        thickness = 0.5.dp,
                        modifier = Modifier.widthIn(max = 140.dp),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Understood", color = WarmWhiteAccent)
                    HorizontalDivider(
                        color = WarmWhiteAccent.copy(alpha = 0.4f),
                        thickness = 0.5.dp,
                        modifier = Modifier.widthIn(max = 80.dp),
                    )
                }
            }
        },
    )
}
