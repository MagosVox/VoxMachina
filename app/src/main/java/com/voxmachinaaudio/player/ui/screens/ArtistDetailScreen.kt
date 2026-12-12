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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.components.FastScrollSidebar
import com.voxmachinaaudio.player.ui.components.FidelityStamp
import com.voxmachinaaudio.player.ui.components.SongItem
import com.voxmachinaaudio.player.ui.components.TrackContextMenu
import com.voxmachinaaudio.player.ui.components.resolveContextMenuAlbumSongs
import com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.util.formatArtistDuration
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive

private enum class ArtistTab { ALBUMS, TRACKS }

/**
 * Artist detail screen — albums or all tracks by one artist.
 *
 *   `AlbumsContent` carries a `FastScrollSidebar` (≥50-album threshold gate, CenterEnd alignment,
 *   24.dp contentPadding gutter). The Tracks tab has none.
 */
@Composable
fun ArtistDetailScreen(
    artistName: String,
    albums: List<AlbumSummary>,
    tracks: List<Song>,
    currentPlayingUri: String?,
    onAlbumTap: (Long) -> Unit,
    onTrackTap: (Song, List<Song>) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAppendToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    onBack: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(ArtistTab.ALBUMS) }
    val voxDims = LocalVoxDimensions.current

    Column(modifier = Modifier.fillMaxSize()) {
        // TM-H-012: replaced hand-rolled Box/Text header with VoxScreenHeader.
        // Drops titleMedium → canonical labelLarge + SemiBold + 4.6.sp + Shadow.
        // Removes padding(horizontal = 48.dp) text-inset workaround — now automatic
        // via registry.H8 affordance-clearance in VoxScreenHeader (Task A fix).
        // Back affordance inline per registry.H8. Lux underline provided by component;
        // the hand-rolled gradient Box below is superseded and removed.
        VoxScreenHeader(
            title = artistName,
            onBack = onBack,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = voxDims.horizontalPadding, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VoxChip(
                    selected = tab == ArtistTab.ALBUMS,
                    onClick = { tab = ArtistTab.ALBUMS },
                    label = { Text("Albums", style = MaterialTheme.typography.labelSmall) },
                )
                VoxChip(
                    selected = tab == ArtistTab.TRACKS,
                    onClick = { tab = ArtistTab.TRACKS },
                    label = { Text("Tracks", style = MaterialTheme.typography.labelSmall) },
                )
            }
            Row {
                IconButton(onClick = onPlayAll) {
                    Icon(Icons.Filled.PlayArrow, "Play All", tint = WarmWhiteAccent)
                }
                IconButton(onClick = onShuffleAll) {
                    Icon(Icons.Filled.Shuffle, "Shuffle All", tint = WarmWhiteAccent)
                }
            }
        }

        when (tab) {
            ArtistTab.ALBUMS -> AlbumsContent(
                albums = albums,
                allTracks = tracks,
                onAlbumTap = onAlbumTap,
                onPlayNext = onPlayNext,
                onAppendToQueue = onAppendToQueue,
                onAddToPlaylist = onAddToPlaylist,
            )
            ArtistTab.TRACKS -> TracksContent(
                tracks = tracks,
                currentPlayingUri = currentPlayingUri,
                onTrackTap = onTrackTap,
                onPlayNext = onPlayNext,
                onAppendToQueue = onAppendToQueue,
                onAddToPlaylist = onAddToPlaylist,
            )
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun AlbumsContent(
    albums: List<AlbumSummary>,
    allTracks: List<Song>,
    onAlbumTap: (Long) -> Unit,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAppendToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
) {
    var contextMenuAlbumId by remember { mutableStateOf<Long?>(null) }
    val haptic = LocalHapticFeedback.current
    val voxDims = LocalVoxDimensions.current

    val listState = rememberLazyListState()
    // Letter index for FastScrollSidebar. 3 inline-loop sites: this + Artists + Albums in
    // LibraryScreen (`:2421`, `:2535`). Folders delegates to `buildFolderLetterIndex`
    // (LibraryScreen.kt:1819 → :1090); Tracks-alphabetical is VM-precomputed
    // (`tracksUiModel.letterIndex` at LibraryScreen.kt:315). Canonical helper:
    // `buildLetterIndexMap(List<String>)` in `FastScrollSidebar.kt`. Consolidate if a
    // 4th inline-loop site is filed. Bucketing: raw `albumName.firstOrNull()` — no
    // article strip (`articleAwareSortKey` in SortWitness.kt is gated to SortMode.ARTIST).
    val letterIndexMap = remember(albums) {
        val map = mutableMapOf<Char, Int>()
        albums.forEachIndexed { index, album ->
            val ch = album.albumName.firstOrNull()?.uppercaseChar() ?: return@forEachIndexed
            val letter = if (ch.isLetter()) ch else '#'
            if (letter !in map) map[letter] = index
        }
        map
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(end = 24.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(albums, key = { "${it.albumName}_${it.albumId}" }) { album ->
                Box {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = { onAlbumTap(album.albumId) },
                                onLongClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    contextMenuAlbumId = album.albumId
                                },
                            )
                            .padding(horizontal = voxDims.horizontalPadding, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                    coil3.compose.SubcomposeAsyncImage(
                        model = album.albumArtUri,
                        contentDescription = album.albumName,
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        loading = { AlbumArtPlaceholderSmall() },
                        error = { AlbumArtPlaceholderSmall() },
                        modifier = Modifier
                            .size(56.dp)
                            .background(MatteBlack, RoundedCornerShape(6.dp))
                            .border(
                                0.5.dp,
                                DimWhite.copy(alpha = 0.08f),
                                RoundedCornerShape(6.dp)
                            ),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = album.albumName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = SoftWhite,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${album.trackCount} ${if (album.trackCount == 1) "track" else "tracks"} \u00B7 ${formatArtistDuration(album.totalDurationMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite,
                        )
                    }
                    // Trailing fidelity stamp.
                    // Right-justified, intrinsic width; name/metadata Column
                    // above takes weight(1f) and ellipsizes. Same padded-bounds discipline as
                    // the Library Albums tab row (LibraryScreen.kt:2610) \u2014 no new padding math.
                    if (album.fidelity != null) {
                        Spacer(modifier = Modifier.width(voxDims.spacerXs))
                        FidelityStamp(fidelity = album.fidelity)
                    }
                }
                if (contextMenuAlbumId == album.albumId) {
                    // Re-resolve, not dismiss — same held-albumId shape as the Library Albums tab. A
                    // mid-flight re-split can orphan a memoized `albumSongs`; `resolveAlbumSongs()`
                    // re-resolves at DISPATCH time against live `allTracks`/`album.albumId`, and the
                    // empty-guard is the ordering clause (an unresolved tap is a no-op, never an
                    // empty-list dispatch). `onPlay` navigates via the live row id (`onAlbumTap`),
                    // so it was never empty-list-exposed; the closures below were.
                    TrackContextMenu(
                        expanded = true,
                        onDismiss = { contextMenuAlbumId = null },
                        onPlay = { onAlbumTap(album.albumId) },
                        onPlayNext = { resolveContextMenuAlbumSongs(allTracks, album.albumId)?.let { onPlayNext?.invoke(it) } },
                        onAddToQueue = { resolveContextMenuAlbumSongs(allTracks, album.albumId)?.let { onAppendToQueue?.invoke(it) } },
                        onAddToPlaylist = onAddToPlaylist?.let { cb ->
                            { resolveContextMenuAlbumSongs(allTracks, album.albumId)?.let { cb(it) } }
                        },
                    )
                }
              }
            }
        }

        if (albums.size >= 50) {
            FastScrollSidebar(
                letterIndexMap = letterIndexMap,
                listState = listState,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

@Composable
private fun TracksContent(
    tracks: List<Song>,
    currentPlayingUri: String?,
    onTrackTap: (Song, List<Song>) -> Unit,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAppendToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
) {
    var contextMenuSongId by remember { mutableStateOf<Long?>(null) }
    val haptic = LocalHapticFeedback.current

    val listState = rememberLazyListState()
    // Suspend per-row title marquees during a fling AND for a settle window after the list
    // stops, so re-arming never collides with the
    // stretch-overscroll recede and freezes it. See rememberDebouncedMarqueeActive / registry.T2b.
    val marqueeActive = rememberDebouncedMarqueeActive(listState)

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        items(tracks, key = { it.id }) { song ->
            Box {
                SongItem(
                    song = song,
                    isPlaying = song.uri == currentPlayingUri,
                    isSelected = false,
                    marqueeActive = marqueeActive,
                    onClick = { onTrackTap(song, tracks) },
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        contextMenuSongId = song.id
                    },
                )
                if (contextMenuSongId == song.id) {
                    TrackContextMenu(
                        expanded = true,
                        onDismiss = { contextMenuSongId = null },
                        onPlay = { onTrackTap(song, tracks) },
                        onPlayNext = { onPlayNext?.invoke(listOf(song)) },
                        onAddToQueue = { onAppendToQueue?.invoke(listOf(song)) },
                        onAddToPlaylist = onAddToPlaylist?.let { cb -> { cb(listOf(song)) } },
                    )
                }
            }
        }
    }
}

@Composable
private fun AlbumArtPlaceholderSmall() {
    VinylGroovePlaceholder(
        modifier = Modifier.fillMaxSize(),
        cornerRadius = 6f,
    )
}
