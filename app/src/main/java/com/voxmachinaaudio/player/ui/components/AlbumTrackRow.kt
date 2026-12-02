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
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.AlbumFidelity
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.formatTrackDuration

/**
 * Canonical album-index row — track number / title / duration.
 *
 * One canonical row shared by the Cantor Obscura panel (`ALBUM` mode) and
 * [com.voxmachinaaudio.player.ui.screens.AlbumDetailScreen] — rather than duplicated, or
 * folded into [SongItem]: a track-number-led row is structurally and semantically distinct from
 * [SongItem] (which carries thumbnail + artist columns inappropriate for an album-internal
 * index). It is the canonical album-index row, declared at `registry.T1a`.
 *
 * **Column layout per `registry.L1` (single overflow strategy per zone) — inherited verbatim:**
 * - Track number: `Modifier.width(IntrinsicSize.Min)` + `widthIn(min = 20.dp)`, `labelSmall`,
 *   `FontFamily.Monospace`, faint color. No overflow — fixed monospace width. Null
 *   [Song.trackNumber] renders as blank (no "—" placeholder).
 * - Title: `Modifier.weight(1f)` + `Modifier.basicMarquee(Int.MAX_VALUE)` (gated on
 *   [marqueeActive]), `bodyLarge`. Marquee is the declared overflow strategy per `registry.L1`.
 *   `SoftWhite` for non-playing rows; `WarmWhiteAccent` for the currently-playing row.
 * - Duration: `Modifier.width(IntrinsicSize.Min)` + `widthIn(min = 32.dp)`, `labelSmall`,
 *   right-aligned. No overflow — fixed width. When [trackFidelity] is non-`null`, a
 *   [FidelityStamp] renders inline immediately before the duration (mirrors [SongItem]'s
 *   trailing-slot placement).
 *
 * **Currently-playing affordance (color-only):** `WarmWhiteAccent` color shift on
 * title ONLY, via `animateColorAsState` over ~150ms `EaseInOutCubic`. No lux underline
 * (`registry.M1` reserves lux for header contexts) and no leading accent bar — this is the row's
 * sole playing indicator, deliberately distinct from [SongItem]'s 3dp leading bar.
 *
 * **Contrast shadows (`contrastShadow = true`):** all three text elements carry
 * `Shadow(color = MatteBlack, offset = Offset.Zero, blurRadius = 12f)` — the
 * veiled-art-scrim contrast floor the Cantor's blurred-album-backdrop rest-open state requires.
 * Callers rendering over a flat `MatteBlack` surface (e.g. Album Detail) pass `false` — the
 * shadow adds nothing there and the KDoc-documented worst-case-white-cover contrast rationale
 * does not apply off the veiled-art scrim.
 *
 * **Tap target:** full row is clickable via [onTrackTap]. When [onLongClick] is non-`null`,
 * the row upgrades to `Modifier.combinedClickable` (long-press for a context menu, mirroring
 * [SongItem]'s haptic-on-long-press pattern); when `null` (the Cantor's usage), the row keeps
 * the plain `Modifier.clickable` it always had — zero behavior change for the Cantor.
 *
 * @param track The track to render. [Song.trackNumber] drives the ordinal column.
 * @param isCurrentlyPlaying Drives the color-only playing affordance on the title.
 * @param onTrackTap Invoked on tap with [track].
 * @param marqueeActive Whether the title's `basicMarquee` may run right now. Default `true`
 *   preserves the Cantor's always-on marquee (it has no scroll-debounce gate). Callers in a debounced scroll context
 *   (Album Detail) pass their gate value — mirrors how [SongItem] gates its own marquee.
 * @param trackFidelity Per-track source-fidelity stamp, rendered via [FidelityStamp] immediately before the duration. `null` (default)
 *   renders nothing — the Cantor's current behavior.
 * @param onLongClick Optional long-press handler. `null` (default) preserves the Cantor's plain
 *   tap-only `clickable`; non-`null` (Album Detail's context-menu trigger) upgrades the row to
 *   `combinedClickable` with haptic feedback on long-press.
 * @param contrastShadow When `true`, applies the `blurRadius = 12f` MatteBlack text
 *   shadows the Cantor's veiled-art scrim requires. `false` (default) omits them — correct for
 *   rows rendered over a flat opaque surface. Do NOT combine `contrastShadow = true` with a
 *   non-null [trackFidelity]: an unshadowed [FidelityStamp] glyph inside a scrim row breaks the
 *   contrast floor (`registry.T1a`). No current caller constructs that combination.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumTrackRow(
    track: Song,
    isCurrentlyPlaying: Boolean,
    onTrackTap: (Song) -> Unit,
    marqueeActive: Boolean = true,
    trackFidelity: AlbumFidelity? = null,
    onLongClick: (() -> Unit)? = null,
    contrastShadow: Boolean = false,
) {
    // Title color cross-fade: SoftWhite <-> WarmWhiteAccent over ~150ms ease-in-out.
    // animateColorAsState is direction-aware — same duration for both transitions.
    // EaseInOutCubic is the established project easing (NowPlayingScreen, MainActivity).
    val titleColor by animateColorAsState(
        targetValue = if (isCurrentlyPlaying) WarmWhiteAccent else SoftWhite,
        animationSpec = tween(durationMillis = 150, easing = EaseInOutCubic),
        label = "albumTrackRowTitleColor",
    )

    val voxDims = LocalVoxDimensions.current
    val haptic = LocalHapticFeedback.current

    // Faint track-number and duration color: SoftWhite at 50% alpha.
    // WarmWhiteAccent.copy(alpha = 0.5f) would shift the hue; SoftWhite at 50% is neutral.
    val faintColor = SoftWhite.copy(alpha = 0.5f)

    val shadowOrNull = if (contrastShadow) {
        Shadow(color = MatteBlack, offset = Offset.Zero, blurRadius = 12f)
    } else {
        null
    }

    val rowClickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            onClick = { onTrackTap(track) },
            onLongClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onLongClick()
            },
        )
    } else {
        Modifier.clickable { onTrackTap(track) }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .then(rowClickModifier)
            // Bucketed row inset: spacerMd horizontal + spacerXs vertical per registry.S1.
            // Both collapse on short-screen Compact via VoxDimensions.shortScreen rule.
            .padding(horizontal = voxDims.spacerMd, vertical = voxDims.spacerXs),
    ) {
        // Track number — left zone, fixed monospace width.
        // widthIn(min = 20.dp) is a sub-bucket sentinel: minimum monospace column width
        // for single-digit track numbers, ensures consistent left-edge alignment across
        // rows whether the album has 5 tracks or 50. Justified by visual rhythm; not a
        // structural spacer that should bucket.
        // Null trackNumber renders as blank (no "—" placeholder — an empty cell is cleaner than a dash).
        Text(
            text = track.trackNumber?.toString() ?: "",
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                shadow = shadowOrNull,
            ),
            color = faintColor,
            maxLines = 1,
            modifier = Modifier.width(IntrinsicSize.Min).widthIn(min = 20.dp),
        )

        // Title — middle zone, weight(1f) + marquee overflow per registry.L1.
        // Inter-column horizontal padding bucketed via voxDims.spacerSm per registry.S2.
        Text(
            text = track.title,
            style = MaterialTheme.typography.bodyLarge.copy(
                shadow = shadowOrNull,
            ),
            color = titleColor,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = voxDims.spacerSm)
                .then(
                    if (marqueeActive) {
                        Modifier.basicMarquee(iterations = Int.MAX_VALUE)
                    } else {
                        Modifier
                    },
                ),
        )

        // Fidelity stamp — trailing slot, immediately before duration. null renders
        // nothing; duration keeps its normal position (mirrors SongItem's placement).
        if (trackFidelity != null) {
            FidelityStamp(fidelity = trackFidelity)
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
        }

        // Duration — right zone, fixed width capped at "0:00:00" max width.
        // formatTrackDuration: ui/util/UiFormatters.kt:76, signature (ms: Long): String.
        // Returns "m:ss" or "h:mm:ss" format; "0:00:00" is the longest possible value.
        // widthIn(min = 32.dp) is a sub-bucket sentinel: minimum column width for the
        // "0:00" duration string at labelSmall, ensures right-edge alignment when the
        // album mixes short tracks and full-hour-plus tracks.
        Text(
            text = formatTrackDuration(track.durationMs),
            style = MaterialTheme.typography.labelSmall.copy(
                shadow = shadowOrNull,
            ),
            color = faintColor,
            maxLines = 1,
            textAlign = TextAlign.End,
            modifier = Modifier
                .width(IntrinsicSize.Min)
                .widthIn(min = 32.dp),
        )
    }
}
