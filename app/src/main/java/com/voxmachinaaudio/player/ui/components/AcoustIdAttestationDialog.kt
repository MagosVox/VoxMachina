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

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionCopy
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
 * Pre-submit attestation dialog ("no silent submission").
 *
 * **Shell (`registry.D1`):** `AlertDialog` + [auramiteBorder] +
 * [VoxDialogTitle] — the same bounded, fixed-text dialog shape as
 * [com.voxmachinaaudio.player.ui.dialogs.QuietSurfaceDialog] /
 * [com.voxmachinaaudio.player.ui.dialogs.HvcAbsentDialog], NOT the
 * `registry.D3` sectioned-scrollable shell
 * [EnrichmentManifestDialog] uses — this body is fixed-length copy plus one
 * runtime integer ([count]), never a library-unbounded list.
 *
 * **Register — invitation to a shared work, not an indemnity form**
 * Names the real, live selection [count]; asks for good-faith
 * tag accuracy, not perfection; states plainly that the fingerprints ride
 * under the listener's OWN account.
 *
 * This dialog IS the enforcement point for no-silent-submission: the caller must only
 * ever reach the real submit call from [onConfirm], never from a bare
 * checkbox tap or list action with no confirmation step between it and the
 * network call.
 */
@Composable
fun AcoustIdAttestationDialog(
    count: Int,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(AcoustIdSubmissionCopy.ATTESTATION_TITLE) },
        text = {
            Text(
                text = AcoustIdSubmissionCopy.attestationBody(count),
                color = SoftWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(AcoustIdSubmissionCopy.ATTESTATION_CONFIRM_ACTION, color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(AcoustIdSubmissionCopy.ATTESTATION_CANCEL_ACTION, color = SoftWhite)
            }
        },
    )
}
