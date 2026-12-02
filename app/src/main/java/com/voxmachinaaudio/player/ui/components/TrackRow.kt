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
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.AlbumFidelity
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.formatTrackDuration

/**
 * Source-agnostic track-row view-model.
 *
 * Extends the [TrackArtThumbnail] convergence (which unified only the
 * art block) into the WHOLE row: [SongItem] (local, Room [Song]) and the
 * network row (network, [NetworkTrack]) share one layout, so this model is the
 * shared intermediate both sources map onto and [TrackRow] renders exactly
 * ONE layout for both.
 *
 * Fields split into two groups:
 * - **Shared** (title, artistLine, artistIsUnknown, album, durationMs,
 *   albumArtUri, isPlaying) — populated by both mappers.
 * - **Optional, source-specific slots** — each defaults to the "absent" value
 *   so the OTHER source's mapper never has to think about it:
 *   - `isSelected` / `trackFidelity` / `formatTag` — LOCAL-only. Selection
 *     tint, per-track fidelity stamp, and the DSD format tag are catalog
 *     concepts; [NetworkTrack.toTrackRowModel] never sets them (network has
 *     no selection affordance and no per-track fidelity witness — deliberate
 *     walls, not oversights).
 *   - `showNetworkLaneIndicator` — NETWORK-only. Lane provenance (the
 *     trailing [NetworkSourceIndicator] "NET" glyph); [Song.toTrackRowModel]
 *     never sets it (local rows carry no lane indicator — there is only one
 *     lane).
 *
 * `album` is carried on the model but is NOT rendered by [TrackRow] — the
 * canon secondary line is artist-only (see [TrackRow] KDoc).
 */
data class TrackRowModel(
    val key: String,
    val title: String,
    val artistLine: String,
    val artistIsUnknown: Boolean,
    val album: String?,
    val durationMs: Long?,
    val albumArtUri: String?,
    val isPlaying: Boolean,
    val isSelected: Boolean = false,
    val trackFidelity: AlbumFidelity? = null,
    val formatTag: String? = null,
    val showNetworkLaneIndicator: Boolean = false,
)

/**
 * Pure mapper — [Song] (Room, local catalog) to the shared [TrackRowModel].
 *
 * Mirrors the exact artist-display rule [SongItem] applies
 * inline: the `"<unknown>"` sentinel renders as "Unknown Artist" in italic.
 * [isPlaying] / [isSelected] / [trackFidelity] / [formatTag] are threaded
 * straight from the caller (unchanged call-site contract — see [SongItem]).
 * `showNetworkLaneIndicator` is never set true here; local rows have no lane.
 */
fun Song.toTrackRowModel(
    isPlaying: Boolean,
    isSelected: Boolean = false,
    trackFidelity: AlbumFidelity? = null,
    formatTag: String? = null,
): TrackRowModel {
    val unknown = artist == "<unknown>"
    return TrackRowModel(
        key = uri,
        title = title,
        artistLine = if (unknown) "Unknown Artist" else artist,
        artistIsUnknown = unknown,
        album = null,
        durationMs = durationMs,
        albumArtUri = albumArtUri,
        isPlaying = isPlaying,
        isSelected = isSelected,
        trackFidelity = trackFidelity,
        formatTag = formatTag,
        showNetworkLaneIndicator = false,
    )
}

/**
 * Pure mapper — [NetworkTrack] to the shared [TrackRowModel].
 *
 * [NetworkTrack.artist] has
 * no `"<unknown>"` sentinel (that is a local-catalog convention) — a `null`
 * artist is network's own honest-absence signal, so it is the null check
 * (not a string comparison) that drives "Unknown Artist" + italic here,
 * adopting the LOCAL canon's *treatment* of an unknown artist without
 * inventing a sentinel network never had. `album` is carried but not
 * rendered (see [TrackRowModel] KDoc); the network row reads artist-only,
 * matching the local canon.
 *
 * `isSelected` / `trackFidelity` / `formatTag` are never set — the
 * songId=0L context-gesture wall (no selection, no per-track fidelity
 * witness on network). `showNetworkLaneIndicator` is always `true` — every
 * network row keeps its trailing lane-provenance glyph (deliberate marker,
 * NOT converged toward local).
 */
fun NetworkTrack.toTrackRowModel(isPlaying: Boolean): TrackRowModel {
    val unknown = artist == null
    return TrackRowModel(
        key = "$serverId:$id",
        title = title,
        artistLine = if (unknown) "Unknown Artist" else artist!!,
        artistIsUnknown = unknown,
        album = album,
        durationMs = durationMs,
        albumArtUri = albumArtUri,
        isPlaying = isPlaying,
        isSelected = false,
        trackFidelity = null,
        formatTag = null,
        showNetworkLaneIndicator = true,
    )
}

/**
 * Shared track-row layout. Renders the
 * LOCAL canon from a
 * source-agnostic [TrackRowModel], so a local [Song] row and a network
 * [NetworkTrack] row are the SAME composable, not two hand-maintained
 * copies.
 *
 * Canon layout:
 * - Now-playing indicator: 3dp accent left-border + accent title color.
 * - [TrackArtThumbnail] (40dp) + 12.dp gap.
 * - Title: `bodyLarge`, marquee-gated by [marqueeActive].
 * - Secondary line: artist only (`bodyMedium`, italic if
 *   [TrackRowModel.artistIsUnknown]) — no album join.
 * - Optional [TrackRowModel.formatTag] line (local DSD-tag convention).
 * - Optional [FidelityStamp] inline before duration (local only).
 * - Duration, rendered only when [TrackRowModel.durationMs] is non-null
 *   (network's is nullable; local's Room [Song.durationMs] is always
 *   populated so this is unconditional for local in practice).
 * - Optional trailing [NetworkSourceIndicator] "NET" lane glyph, rendered
 *   only when [TrackRowModel.showNetworkLaneIndicator] — the one visual
 *   difference deliberately kept between the two sources.
 *
 * Interaction: [onLongClick] is nullable — when present, the row uses
 * [combinedClickable] with a long-press haptic (the local canon, carrying
 * selection/context-menu affordance); when `null`, the row uses a plain
 * [clickable] with NO long-press path at all (the network canon — the
 * songId=0L context-gesture wall: network gets
 * navigation-only tap, never a long-press slot to leave dormant).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackRow(
    model: TrackRowModel,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    marqueeActive: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val bgColor = when {
        model.isSelected -> WarmWhiteAccent.copy(alpha = 0.12f)
        model.isPlaying -> WarmWhiteAccent.copy(alpha = 0.08f)
        else -> null
    }

    val haptic = LocalHapticFeedback.current
    val voxDims = LocalVoxDimensions.current

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (bgColor != null) Modifier.background(bgColor) else Modifier)
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickable(
                        onClick = onClick,
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongClick()
                        },
                    )
                } else {
                    Modifier.clickable(onClick = onClick)
                },
            )
            // vertical = spacerSm: local and network rows share the token so both
            // lists breathe identically.
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (model.isPlaying) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(40.dp)
                    .background(WarmWhiteAccent, RoundedCornerShape(1.5.dp)),
            )
            Spacer(modifier = Modifier.width(8.dp))
        }

        // Album art thumbnail (40dp, rounded corners) — the shared [TrackArtThumbnail].
        TrackArtThumbnail(artUri = model.albumArtUri)

        // 12.dp art→text gap — row-layout concern, deliberately NOT part of the
        // shared thumbnail (see TrackArtThumbnail's KDoc).
        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = model.title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (model.isPlaying) WarmWhiteAccent else SoftWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // Marquee suspended while the list is scrolling (marqueeActive=false),
                // restored on every visible row when it comes to rest. basicMarquee
                // adds an unbounded measure pass plus a perpetual main-thread animation
                // per overflowing title; animating ~15 of them DURING a fling is the
                // dominant UI-thread jank source on weak devices (measured: G8 gfxinfo
                // under fling — Slow-UI-thread events dominate; 0 bitmap-upload, ~0 draw
                // jank). A title cannot be read mid-fling anyway, so suspending loses
                // nothing; at rest, all visible long titles scroll as before. Pairs with
                // basicMarquee's ~1.2s start delay so scroll-pause-scroll won't thrash.
                modifier = if (marqueeActive) Modifier.basicMarquee(iterations = Int.MAX_VALUE) else Modifier,
            )
            Text(
                text = model.artistLine,
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                fontStyle = if (model.artistIsUnknown) FontStyle.Italic else FontStyle.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (model.formatTag != null) {
                Text(
                    text = model.formatTag,
                    style = MaterialTheme.typography.labelSmall,
                    color = BadgeBitPerfect.copy(alpha = 0.7f),
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Fidelity stamp — inline, immediately before duration. null renders
        // nothing; duration keeps its normal trailing position. LOCAL-only slot.
        if (model.trackFidelity != null) {
            FidelityStamp(fidelity = model.trackFidelity)
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
        }

        // Duration — omitted (not a fabricated "--:--") when the source never
        // populated it. Local's Room Song.durationMs is a non-null Long, so this
        // is unconditional in practice for local; network's is nullable.
        if (model.durationMs != null) {
            Text(
                text = formatTrackDuration(model.durationMs),
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }

        // Lane-provenance glyph — NETWORK-only slot, deliberately NOT converged
        // toward local (local has no lane to disclose).
        if (model.showNetworkLaneIndicator) {
            Spacer(Modifier.width(voxDims.spacerSm))
            NetworkSourceIndicator()
        }
    }
}
