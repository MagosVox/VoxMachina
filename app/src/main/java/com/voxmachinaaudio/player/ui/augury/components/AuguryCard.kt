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
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.augury.AuguryCardRenderState
import com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.DisabledDimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
  * Renders a single Rediscovery Augury card in the SMART section (rendered as child of `AuguryDisclosureCard`).
 *
 * **Visual posture:** the card
 * mirrors [com.voxmachinaaudio.player.ui.screens.PlaylistListScreen.ManualPlaylistCard]
 * exactly — single dense row with VinylGroove placeholder, title + track count column,
 * Play + Shuffle IconButtons. Editorial richness (subtitle, explanation, continuous
 * affordance, stale badge, closing line, Save action) lives in the tap-through detail
 * surface so the shelf row reads at the same density as user-authored playlists.
 *
 * **Tap-through:** [onTap] navigates to [AuguryDetailScreen]. The detail screen owns
 * subtitle, explanation, the Save-as-manual affordance, and the stale indicator.
 *
 * **Stale rendering:** the row dims to `alpha = 0.6f` when [AuguryCardRenderState.isStale]
 * is true; no separate badge at this surface (the badge lives on the detail surface).
 *
 * **Title pre-substituted** — raw template tokens never reach this composable.
 *
 * @param cardState The resolved card state from [AuguryShelfViewModel]. All fields pre-substituted.
 * @param onTap Navigate to the detail screen for this card.
 * @param onPlay Start playback of this card's track list in order.
 * @param onShuffle Start shuffled playback of this card's track list.
 * @param enabled False suspends the card's whole interaction — tap, Play and Shuffle — while the
 *   Playlists tab's export selection mode is on. Disabled, never
 *   swallowed: the controls are `enabled = false` (Play and Shuffle in the shipped disabled dim), so a
 *   tap falls through, and there is no alpha recede. Default true leaves every other caller unchanged.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
public fun AuguryCard(
    cardState: AuguryCardRenderState,
    onTap: () -> Unit,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    marqueeActive: Boolean = true,
) {
    val canPlay = cardState.trackCount > 0 && enabled
    val rowAlpha = if (cardState.isStale) 0.6f else 1.0f

    Row(
        modifier = modifier
            .fillMaxWidth()
            .alpha(rowAlpha)
            .background(MatteBlack.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .border(1.dp, DimWhite.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onTap)
            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VinylGroovePlaceholder(
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)),
            cornerRadius = 0f,
        )
        Spacer(modifier = Modifier.width(12.dp))
        androidx.compose.foundation.layout.Column(modifier = Modifier.weight(1f)) {
            // Title marquee: long resolved titles like "By the Same Hand: Ralph Vaughan Williams"
            // would ellipsize on narrow devices; both title AND subtitle marquee at this surface.
            Text(
                cardState.title,
                style = MaterialTheme.typography.bodyLarge,
                color = SoftWhite,
                maxLines = 1,
                modifier = Modifier.basicMarquee(iterations = if (marqueeActive) Int.MAX_VALUE else 0),
            )
            // Subtitle marqueed in place of track count — Augury cards' differentiator is editorial
            // recognition; the shelf surfaces flavor text. Track count remains on the detail surface.
            Text(
                cardState.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                maxLines = 1,
                modifier = Modifier.basicMarquee(iterations = if (marqueeActive) Int.MAX_VALUE else 0),
            )
        }
        IconButton(onClick = onPlay, enabled = canPlay) {
            Icon(
                Icons.Filled.PlayArrow, "Play",
                tint = if (canPlay) WarmWhiteAccent else DisabledDimWhite,
                modifier = Modifier.size(22.dp),
            )
        }
        IconButton(onClick = onShuffle, enabled = canPlay) {
            Icon(
                Icons.Filled.Shuffle, "Shuffle",
                tint = if (canPlay) WarmWhiteAccent else DisabledDimWhite,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
