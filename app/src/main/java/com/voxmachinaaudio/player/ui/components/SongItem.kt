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

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.data.AlbumFidelity
import com.voxmachinaaudio.player.data.Song

/**
 * Single song item in the Library list.
 *
 * 40dp album art thumbnail, title (scrolling marquee, gated by [marqueeActive]),
 * artist, duration.
 * Currently playing indicator: WarmWhiteAccent left border.
 * Selection indicator: accent background tint.
 *
 * [SongItem] is a thin adapter over
 * the source-agnostic [TrackRow] — the LOCAL canon layout (this composable's
 * own rendering, byte-for-byte) is shared with the network browse row via
 * [TrackRowModel] / [Song.toTrackRowModel].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SongItem(
    song: Song,
    isPlaying: Boolean,
    isSelected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    formatTag: String? = null,
    /**
     * Per-track source-fidelity stamp.
     * Rendered inline immediately before the duration text via [FidelityStamp];
     * `null` renders nothing and duration keeps its normal position. Opt-in, `null` by
     * default: [SongItem] is shared across the Tracks tab, playlists, and Augury — only
     * [com.voxmachinaaudio.player.ui.screens.AlbumDetailScreen]'s track list passes
     * this, so other callers are unaffected.
     */
    trackFidelity: AlbumFidelity? = null,
    /**
     * Whether this row's title may run its scrolling marquee right now. Callers in a
     * scrollable list should pass a *debounced* scroll-gate — see
     * `rememberDebouncedMarqueeActive` in `ui.util.MarqueeGate` — which suspends the marquee
     * during a fling AND for a short settle window after the list stops, then resumes it.
     * Passing the raw `!listState.isScrollInProgress` is INSUFFICIENT: re-arming the marquee
     * on the settle frame swaps `Modifier.basicMarquee` into every visible row at once — a
     * synchronized relayout that preempts the stretch-overscroll recede and freezes it (the
     * tap-decouple defect, `registry.T2b`). `basicMarquee`
     * on every visible row is the dominant UI-thread jank source on weaker devices
     * while scrolling (measured: G8 gfxinfo — Slow-UI-thread events under fling, zero
     * bitmap-upload / draw-command jank). Default `true` preserves always-on marquee
     * for callers outside a scroll context (and existing tests).
     */
    marqueeActive: Boolean = true,
    modifier: Modifier = Modifier,
) {
    TrackRow(
        model = song.toTrackRowModel(
            isPlaying = isPlaying,
            isSelected = isSelected,
            trackFidelity = trackFidelity,
            formatTag = formatTag,
        ),
        onClick = onClick,
        onLongClick = onLongClick,
        marqueeActive = marqueeActive,
        modifier = modifier,
    )
}
