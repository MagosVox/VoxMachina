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

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
 * One-time first-run disclosure dialog. Invites the listener to discover the concealed tap/hold/swipe
 * surfaces (Pipeline Peek, Queue, Cantor Obscura, the Pressing Sheet) that the
 * deliberately minimal player conceals in plain sight.
 *
 * **Shell (registry.D1):** `AlertDialog` + [auramiteBorder] + [VoxDialogTitle],
 * matching the canonical pattern (see `HvcAbsentDialog`, `LibraryManagementScreen`'s
 * acquisition-consent dialog, `EqScreen`'s AutoEQ-info dialog).
 *
 * **Dismiss-only — no Accept/Decline branching** (this is
 * disclosure, not consent). A single button doubles as `confirmButton`,
 * mirroring `EqScreen`'s `showAutoEqInfo` dialog's own single-"OK"-button
 * shape rather than `HvcAbsentDialog`'s two-button remedy shape (there is no
 * second action here to offer).
 *
 * [onDismiss] is the ONE funnel every exit path routes through:
 * both `onDismissRequest` (scrim-tap, system back) and the button's `onClick`
 * call this same lambda, so no exit path can leave the persisted `markSeen()`
 * write unissued. The caller (`MainActivity`) is responsible for wiring
 * [onDismiss] to `PlaybackViewModel.markQuietSurfaceSeen()` — this composable
 * has no ViewModel awareness of its own (same shell-only precedent as
 * `HvcAbsentDialog`).
 *
 * Copy is LOCKED — do not paraphrase.
 */
@Composable
public fun QuietSurfaceDialog(
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("The Quiet Surface") },
        text = {
            Text(
                text = "Every surface answers — tap, hold, or swipe upwards or " +
                    "downwards, and the Engine shall reveal its depths to the curious.",
                color = SoftWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Understood", color = WarmWhiteAccent)
            }
        },
    )
}
