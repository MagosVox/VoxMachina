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

package com.voxmachinaaudio.player.ui.augury.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.augury.AuguryCardRenderState
import com.voxmachinaaudio.player.ui.augury.AuguryDetailState
import com.voxmachinaaudio.player.ui.augury.AuguryDetailViewModel
import com.voxmachinaaudio.player.ui.components.SongItem
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive
import com.voxmachinaaudio.player.data.db.toSong

/**
 * Tap-through detail screen for an Augury card.
 *
 * Structure:
 *  - Title (large; marquee if overflows — via [VoxScreenHeader] tier-2 marquee fallback,
  *    registry.H4 Tier2Marquee).
 *  - Lux underline (provided by [VoxScreenHeader] per registry.H5 — Geometric Canon gold
 *    divider. The lux underline is the canonical divider below the title).
 *  - Explanation prose (1-3 sentences; pre-substituted, teaching-period applied by ViewModel).
 *  - Track count.
 *  - Track list via [SongItem].
 *
 * Save-as-manual is available at this surface as well as the SMART tab card.
 *
 * **Font sizing:** no `.copy(fontSize = N.sp)` overrides; [MaterialTheme.typography] governs sizing.
 *
 * **Save-as-manual IconButton:**
 * Save is an IconButton. [AuguryDetailState.Ready.forkedPlaylistTitle]
 * provides the pre-computed fork title; the composable delivers it to [onSaveAsManual].
 *
 * @param cardState Card state from the SMART tab. Slug and dayKey are used as nav arguments.
 *   Title and explanation are pre-substituted by the shelf ViewModel.
 * @param viewModel [AuguryDetailViewModel] for track loading.
 * @param onBack Navigate back to the previous destination in the Playlists NavController.
 * @param onPlay Start playback of the card's track list in order.
 * @param onShuffle Start shuffled playback.
 * @param onSaveAsManual Fork as a manual playlist with date-stamp suffix.
 *   Receives the pre-computed forked title from [AuguryDetailState.Ready.forkedPlaylistTitle].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
public fun AuguryDetailScreen(
    cardState: AuguryCardRenderState,
    viewModel: AuguryDetailViewModel,
    onBack: () -> Unit,
    onPlay: (List<Long>) -> Unit,
    onShuffle: (List<Long>) -> Unit,
    onSaveAsManual: (forkedTitle: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val detailState by viewModel.detailState.collectAsStateWithLifecycle()

    LaunchedEffect(cardState.slug, cardState.dayKey) {
        viewModel.load(cardState)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MatteBlack),
    ) {
        // Title header — VoxScreenHeader handles marquee via registry.H4 Tier2Marquee
        // when the title overflows all Tier0 and Tier1 candidates.
        VoxScreenHeader(
            title = cardState.title,
            onBack = onBack,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        when (val state = detailState) {
            is AuguryDetailState.Loading -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = WarmWhiteAccent)
                }
            }

            is AuguryDetailState.Ready -> {
                val listState = rememberLazyListState()
                // Suspend per-row title marquees during a fling AND for a settle window after
                // the list stops, so re-arming never collides with
                // the stretch-overscroll recede and freezes it. See rememberDebouncedMarqueeActive
                // / registry.T2b.
                val marqueeActive = rememberDebouncedMarqueeActive(listState)
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = voxDims.horizontalPadding,
                        vertical = voxDims.spacerSm,
                    ),
                    verticalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                ) {
                    // Description (the explanation) — centered above track count (mirrors PlaylistDetailScreen layout posture).
                    if (state.explanation.isNotBlank()) {
                        item(key = "explanation") {
                            Text(
                                text = state.explanation,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    color = SoftWhite.copy(alpha = 0.85f),
                                    fontStyle = FontStyle.Italic,
                                ),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    // Track count — centered.
                    item(key = "track_count") {
                        Text(
                            text = "${state.trackCount} ${if (state.trackCount == 1) "track" else "tracks"}",
                            style = MaterialTheme.typography.bodyMedium.copy(
                                color = DimWhite,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    // Action row: Play / Shuffle centered; Save absolute-positioned at the
                    // rightmost edge so Play/Shuffle do NOT shift off-center when Save is
                    // present. Box overlay: inner Row aligned
                    // Center; Save IconButton aligned CenterEnd.
                    item(key = "actions") {
                        Box(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.align(Alignment.Center),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val canPlay = state.songIds.isNotEmpty()
                                IconButton(
                                    onClick = { onPlay(state.songIds) },
                                    enabled = canPlay,
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.PlayArrow,
                                        contentDescription = "Play All",
                                        tint = if (canPlay) WarmWhiteAccent else DimWhite.copy(alpha = 0.3f),
                                    )
                                }
                                IconButton(
                                    onClick = { onShuffle(state.songIds) },
                                    enabled = canPlay,
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Shuffle,
                                        contentDescription = "Shuffle All",
                                        tint = if (canPlay) WarmWhiteAccent else DimWhite.copy(alpha = 0.3f),
                                    )
                                }
                            }
                            IconButton(
                                onClick = { onSaveAsManual(state.forkedPlaylistTitle) },
                                modifier = Modifier.align(Alignment.CenterEnd),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.BookmarkAdd,
                                    contentDescription = "Save as playlist",
                                    tint = WarmWhiteAccent.copy(alpha = 0.7f),
                                )
                            }
                        }
                    }

                    items(state.songs, key = { it.id }) { entity ->
                        SongItem(
                            song = entity.toSong(),
                            isPlaying = false,
                            isSelected = false,
                            marqueeActive = marqueeActive,
                            onClick = { onPlay(listOf(entity.id)) },
                            onLongClick = {},
                        )
                    }
                }
            }
        }
    }
}
