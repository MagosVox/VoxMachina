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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test preview for Twin Naves Gate 4 (F4b disposition) — [QueueRail]'s
 * container-width centering.
 *
 * TA1 (what tested): [QueueRail] at widthDp = 563 — a representative embedded-pane width
 *   narrower than the device/screenWidthDp it would previously have (wrongly) read (see
 *   QueueRail.kt:137-152, the `BoxWithConstraints.maxWidth` container-width read that
 *   replaced the old `LocalConfiguration.current.screenWidthDp` read). The rail's
 *   `contentPadding` is derived from `(containerWidthDp - itemWidth) / 2`, so at this
 *   width the current (centered) item's tile sits centered in the 563dp pane with its
 *   left/right neighbors peeking at the edges — the concrete centering proof the gate's
 *   INV-4b fix targets.
 *
 * TA2 (user-observable): the now-playing tile (Auramite glow ring) sits centered in the
 *   embedded pane, not offset toward one edge, with the previous/next tiles' thumbnails
 *   visibly peeking at both edges.
 *
 * [QueueRail] is fully hoisted (`displayOrder`/`currentDisplayIndex`/`initialDisplayIndex`/
 * callbacks only — no ViewModel reference), so it previews directly with fixture
 * [QueueDisplayEntry] data.
 */
@PreviewTest
@Preview(name = "QueueRail Gate 4 — centered in embedded pane (563×140)", widthDp = 563, heightDp = 140)
@Composable
private fun QueueRailGate4EmbeddedPaneCentering() {
    val entries = (1..5).map { n ->
        QueueDisplayEntry(
            displayIndex = n - 1,
            rawIndex = n - 1,
            entryId = n.toLong(),
            request = OneFilePlaybackRequest(
                id = n.toLong(),
                uriString = "content://media/external/audio/media/$n",
                displayName = "Track $n",
                artist = "Pink Floyd",
                albumArtUri = null,
            ),
        )
    }
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(563, 140)) {
            QueueRail(
                displayOrder = entries,
                currentDisplayIndex = 2,
                initialDisplayIndex = 2,
                onTrackTap = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MatteBlack),
            )
        }
    }
}
