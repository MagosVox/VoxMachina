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
import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite

/**
 * Canonical refusal dialog for the E16 unverifiable-fidelity download cohort.
 *
 * Shown from NowPlayingScreen when an [com.voxmachinaaudio.player.engine.EngineError]
 * carrying [DownloadFailureReason.MimeUnverifiable] reaches the error surface. The
 * octet-stream cohort earns dialog real estate — unlike the E15 transcoding bubble —
 * because the recovery action is user-actionable (a server-side fix), and the copy must
 * teach it. True MIME mismatches (genuine transcoding, E15) keep the bubble path.
 *
 * **Reuses the canonical `AlertDialog` + [Modifier.auramiteBorder] + [VoxDialogTitle]
 * shape** ([RestartIdentificationDialog] precedent).
 *
 * **Single "Understood" action — deliberately.** No Allow, no Retry, no opt-in
 * affordance: there is no escape hatch (the refusal is
 * structural, and a per-server trust store is doctrinally REFUSED). The user's recovery
 * path is the server's firmware or MIME configuration, named in the body copy. Label
 * parity with the sibling teaching dialogs (HvcAbsentDialog / QuietSurfaceDialog).
 *
 * The title carries no bracketed error code — no dialog title in the codebase does; the
 * "[E16]" designation remains on the `userVisibleCopy`/`displayMessage` surfaces
 * (EngineError.summary/detail).
 *
 * @param reason The typed refusal — supplies the failed track's `displayName` (when
 *   known, threaded in at the PlaybackService bridge), the server's `friendlyName`
 *   (when known), and the advertised MIME for the body copy.
 * @param onDismiss Dismisses the underlying error (and with it this dialog).
 */
@Composable
fun MimeUnverifiableDialog(
    reason: DownloadFailureReason.MimeUnverifiable,
    onDismiss: () -> Unit,
) {
    // Causal context: name the track that
    // triggered the refusal so a delayed encounter reads coherently. Null-safe
    // fallback reads cleanly without the name.
    val trackPhrase = reason.trackDisplayName?.let { "'$it' could not be downloaded" }
        ?: "A track could not be downloaded"
    val serverPhrase = reason.serverFriendlyName?.let { "Your server ('$it')" } ?: "Your server"
    // The advertised MIME can arrive blank (a request enqueued without one); the
    // fallback branch is a complete, self-quoted phrase — no reliance on wrapper
    // apostrophes for quote balance.
    val advertisedPhrase = reason.advertised.takeIf { it.isNotBlank() }
        ?.let { "such as '$it'" }
        ?: "such as 'audio/flac' or 'audio/wav'"
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Unverifiable Fidelity") },
        text = {
            Text(
                "$trackPhrase: Vox cannot verify the original fidelity of the file. " +
                    "$serverPhrase sent it as '${DownloadFailureReason.OCTET_STREAM_MIME}' " +
                    "instead of declaring a specific audio type $advertisedPhrase.\n\n" +
                    "Vox will not write files of unverifiable fidelity to your library. " +
                    "Streaming continues to work when the decoded content matches the " +
                    "declared format — playback reads the content itself, not the " +
                    "MIME header.\n\n" +
                    "To enable downloads from this server, update its firmware or MIME " +
                    "configuration so it reports proper audio types.\n\n" +
                    "This notice is given once per server: until the server's configuration " +
                    "is fixed, further downloads from it will be refused without another notice.",
                style = MaterialTheme.typography.bodyMedium,
                color = SoftWhite,
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Understood", color = SoftWhite)
            }
        },
    )
}
