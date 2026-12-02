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

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.albumTracksInOrder
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite

/**
 * Re-resolve an album's songs at context-menu action DISPATCH time. Pure — the single
 * derivation point for both the Library Albums-tab and ArtistDetail album-row context menus.
 *
 * A mid-flight album re-split can land while a context menu is open: the live song feed
 * ([allSongs]) updates one recomposition before the derived album rows catch up, so a
 * same-frame tap that read a memoized closure could dispatch an EMPTY list — a silent
 * queue-wipe no-op. This resolver filters [allSongs] against the row's current [albumId]
 * at call time and returns `null` (not an empty list) when nothing resolves, so the caller
 * NO-OPS instead of dispatching an empty list. That null-vs-empty distinction IS the
 * ordering clause: the click callback dispatch, not merely the next recomposition, is
 * gated against the empty read.
 *
 * The returned songs are ordered disc -> track number -> collated title via the shared
 * [albumTracksInOrder] derivation point, matching `MusicRepository.tracksByAlbum`, so dispatch
 * (Play / Play Next / Add to Queue / Add to Playlist) sends the DAC tracks in album order,
 * not library-feed order.
 *
 * @return the album's songs in disc/track order, or `null` when the resolution is empty
 *   (caller no-ops).
 */
internal fun resolveContextMenuAlbumSongs(allSongs: List<Song>, albumId: Long): List<Song>? =
    albumTracksInOrder(allSongs, albumId).takeIf { it.isNotEmpty() }

/**
 * Context menu for Play / Play Next / Add to Queue / Add to Playlist.
 * Used on long-press of artist rows, album rows, and track rows.
 */
@Composable
fun TrackContextMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = modifier.auramiteBorderSmall(),
    ) {
        DropdownMenuItem(
            text = { Text("Play", color = SoftWhite, style = MaterialTheme.typography.bodySmall) },
            onClick = { onPlay(); onDismiss() },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        )
        DropdownMenuItem(
            text = { Text("Play Next", color = SoftWhite, style = MaterialTheme.typography.bodySmall) },
            onClick = { onPlayNext(); onDismiss() },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        )
        DropdownMenuItem(
            text = { Text("Add to Queue", color = SoftWhite, style = MaterialTheme.typography.bodySmall) },
            onClick = { onAddToQueue(); onDismiss() },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        )
        if (onAddToPlaylist != null) {
            DropdownMenuItem(
                text = { Text("Add to Playlist", color = SoftWhite, style = MaterialTheme.typography.bodySmall) },
                onClick = { onAddToPlaylist(); onDismiss() },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            )
        }
    }
}
