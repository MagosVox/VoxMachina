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

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * **Per-track edition picker + art-grid.** Its tap-to-select is
 * the `ManageDuplicatesScreen.kt:707-875` Prefer/Split interaction grammar's whole-tile
 * variant: a candidate tile plays the role `MemberRow`'s Prefer action does,
 * collapsed into one gesture since there is no separate "split" concept
 * here.
 *
 * **One surface for both purposes** — the art-grid IS the
 * picker: each tappable cover tile ([EnrichmentCoverArt], local-file-only)
 * doubles as the edition option. A separate list-of-text-rows picker
 * beside a decorative art-grid would duplicate the same N candidates twice
 * on screen for no benefit.
 *
 * **Bounded grid, not a scrolling strip (registry.L2 amendment).**
 * The candidate set is capped at 6 (eager-seal cap) — small enough
 * that a fixed, chunked grid (never a `LazyRow`/`LazyVerticalGrid`, both of
 * which introduce their own nested-scroll concerns inside this screen's own
 * `LazyColumn`) reads more naturally for at-a-glance edition COMPARISON than
 * a horizontal-scroll chip strip. Tile size and column count are
 * [com.voxmachinaaudio.player.ui.util.VoxDimensions.editionArtTileSize] /
 * [com.voxmachinaaudio.player.ui.util.VoxDimensions.editionPickerColumns]
 * — bucketed, never hardcoded dp.
 *
 * **48dp touch floor.** [editionArtTileSize] already clears 48dp at every
 * bucket by construction; each tile is additionally wrapped in an explicit
 * `Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)` so the floor holds
 * even if a future bucket tuning pass ever steps the token below it.
 *
 * A single-candidate row never reaches this composable — callers gate on
 * `candidates.size > 1` (this component renders whatever list it's handed,
 * with no internal "only if multi" guard, so a caller passing exactly one
 * candidate would render a one-tile "grid," which is harmless but pointless;
 * the real gate lives at the call site per [EnrichmentReviewViewModel.requiresPick][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.requiresPick]'s
 * own `candidateCount > 1` predicate).
 */
@Composable
fun EnrichmentEditionPicker(
    candidates: List<EnrichmentCandidateEntity>,
    selectedRank: Int?,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = modifier.fillMaxWidth(),
        // Centre the "Multiple editions found"
        // label and the art-grid rows, rather than left-packing them.
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = EnrichmentReviewCopy.CHOOSE_EDITION_LABEL,
            style = MaterialTheme.typography.labelMedium,
            color = SoftWhite,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        candidates.sortedBy { it.rank }.chunked(voxDims.editionPickerColumns).forEach { rowCandidates ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                // Centre the tiles within the row — matters most for a final
                // partial row (fewer than editionPickerColumns tiles) and when
                // the whole grid is narrower than the available width.
                horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm, Alignment.CenterHorizontally),
            ) {
                rowCandidates.forEach { candidate ->
                    EditionTile(
                        candidate = candidate,
                        selected = candidate.rank == selectedRank,
                        onSelect = { onSelect(candidate.rank) },
                        tileSize = voxDims.editionArtTileSize,
                    )
                }
            }
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }
    }
}

@Composable
private fun EditionTile(
    candidate: EnrichmentCandidateEntity,
    selected: Boolean,
    onSelect: () -> Unit,
    tileSize: androidx.compose.ui.unit.Dp,
) {
    val voxDims = LocalVoxDimensions.current
    val caption = candidate.fetchedAlbum?.takeIf { it.isNotBlank() } ?: "Unknown Album"
    val subCaption = listOfNotNull(
        candidate.fetchedAlbumArtist?.takeIf { it.isNotBlank() },
        candidate.fetchedYear?.takeIf { it.isNotBlank() },
    ).joinToString(" · ").ifBlank { null }

    Column(
        modifier = Modifier.width(tileSize),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .then(Modifier.width(tileSize).height(tileSize))
                .clip(RoundedCornerShape(voxDims.spacerXs))
                .then(
                    if (selected) {
                        Modifier.border(2.dp, WarmWhiteAccent, RoundedCornerShape(voxDims.spacerXs))
                    } else {
                        Modifier
                    },
                )
                // The tappable tile
                // would otherwise carry no semantics/contentDescription; a screen-reader
                // user would hit an unlabeled tap target. Built from the SAME
                // caption text this tile visually renders.
                .semantics {
                    contentDescription = EnrichmentReviewCopy.editionTileContentDescription(caption, subCaption, selected)
                }
                .clickable(onClick = onSelect),
        ) {
            EnrichmentCoverArt(
                locator = candidate.artLocator,
                modifier = Modifier.fillMaxWidth().height(tileSize),
                cornerRadiusDp = voxDims.spacerXs,
            )
            if (selected) {
                MarkerPill(
                    label = "SELECTED",
                    color = WarmWhiteAccent,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(voxDims.spacerXxs),
                )
            }
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXxs))
        Text(
            text = caption,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) WarmWhiteAccent else SoftWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(tileSize),
        )
        if (subCaption != null) {
            Text(
                text = subCaption,
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(tileSize),
            )
        }
    }
}
