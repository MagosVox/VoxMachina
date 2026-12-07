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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Review-queue "checking…" skeleton row.
 *
 * A song mid-pipeline (fetch not yet terminal) renders as THIS row rather
 * than being absent ("vanishing reads as a
 * bug"). Mirrors [GhostSongItem]'s faded-placeholder PATTERN (static
 * `alpha`, not an animated shimmer — matches the one existing skeleton-row
 * precedent in this codebase rather than inventing a new motion idiom) but
 * matches the REAL [ReviewQueueRowSurface]-family row's own element budget
 * (title + artist + a pill-placeholder + a count-cue-placeholder) so the
 * list does not jump on resolve (do NOT reuse
 * [GhostSongItem] verbatim; its shape is title+artist only and its app-wide
 * meaning is "gone/not available," a different semantic than "still
 * resolving").
 */
@Composable
fun EnrichmentResolvingRow(
    title: String,
    artist: String,
    /** Stage-specific progress text (e.g. "Identifying…") — see
     *  [EnrichmentReviewCopy.resolvingLabel]. Defaults to the generic
     *  [EnrichmentReviewCopy.CHECKING_LABEL] so a caller that has no stage
     *  still renders sensibly. */
    stageLabel: String = EnrichmentReviewCopy.CHECKING_LABEL,
    modifier: Modifier = Modifier,
    /** Field defect 2 — the song's own current embedded art
     *  ([com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Resolving.existingAlbumArtUri]),
     *  rendered the SAME as [com.voxmachinaaudio.player.ui.components.EnrichmentCurrentArt]
     *  everywhere else in the queue — `null` falls to that composable's own
     *  vinyl-placeholder fallback, never a bare grey box. */
    existingAlbumArtUri: String? = null,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .alpha(0.55f)
            // The SAME padding ReadyQueueRow's own Row uses
            // (`EnrichmentReviewQueueScreen.kt`), not a different
            // horizontal/vertical pair: a mismatched pair would shift this row's leading
            // art/text indent and row height out of alignment with every
            // other row in the same LazyColumn.
            .padding(horizontal = voxDims.spacerXs, vertical = voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The track's CURRENT embedded art, same source and
        // same fallback every other row in this list uses (never a bare
        // placeholder box just because the song is still mid-pipeline).
        EnrichmentCurrentArt(
            uri = existingAlbumArtUri,
            modifier = Modifier.size(44.dp),
            cornerRadiusDp = 4.dp,
        )
        Spacer(modifier = Modifier.width(voxDims.spacerSm))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = LocalTextContrastColors.current.lead,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = artist,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(voxDims.spacerSm))
        // Pill-placeholder — matches the real row's MarkerPill footprint.
        Box(
            modifier = Modifier
                .width(64.dp)
                .height(18.dp)
                .background(DimWhite.copy(alpha = 0.15f), RoundedCornerShape(voxDims.spacerXs)),
        )
        Spacer(modifier = Modifier.width(voxDims.spacerXs))
        Text(
            text = stageLabel,
            style = MaterialTheme.typography.labelSmall,
            color = LocalTextContrastColors.current.tertiary,
        )
    }
}
