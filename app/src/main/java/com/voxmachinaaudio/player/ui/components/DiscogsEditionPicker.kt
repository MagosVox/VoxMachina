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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * **Per-song release picker.**
 *
 * **Adapts [EnrichmentEditionPicker][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentEditionPicker]'s
 * own GRAMMAR** (named delta below), never
 * a hand-rolled parallel interaction: `selectedRank == candidate.rank`
 * selected-state, a [MarkerPill] `"SELECTED"` indicator, single `Int`
 * tap-to-select callback. **Named delta — TEXT rows with a small LEADING
 * thumbnail, not a chunked art-grid.** A single-column [LazyColumn] of text
 * rows (release title / year / label / catalog number) replaces the chunked
 * art-tile grid — Discogs' own candidate set is already bounded
 * ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchPass.MAX_CANDIDATES] = 5),
 * small enough that a plain list needs no chunking.
 *
 * **Transient Discogs art preview (display-only).** Each row
 * carries a small leading [DiscogsRemoteThumbnail][com.voxmachinaaudio.player.ui.components.DiscogsRemoteThumbnail] —
 * a governed, NON-CACHED remote fetch of Discogs' own search-result
 * `cover_image`/`thumb` ([DiscogsCandidateEntity.imageUrl]), display-only
 * and NEVER embedded/persisted (that composable's own KDoc for the full
 * hard-rule set). This is display-scoped ONLY — the write policy itself is
 * unchanged: [DiscogsFieldComparison][com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFieldComparison]
 * still carries no ART field, and no accept path ever writes a cover image.
 *
 * A single-candidate row never reaches this composable — callers gate on
 * `candidates.size > 1`, mirroring [EnrichmentEditionPicker]'s own call-site
 * gate (`candidateCount > 1`, that component's own KDoc).
 */
@Composable
fun DiscogsEditionPicker(
    candidates: List<DiscogsCandidateEntity>,
    selectedRank: Int?,
    onSelect: (Int) -> Unit,
    /** Threaded straight
     *  through to [DiscogsRemoteThumbnail]'s own required gate; see that
     *  composable's own KDoc. No default — every caller must supply the
     *  live consent value explicitly. */
    egressConsentEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = DiscogsReviewCopy.CHOOSE_EDITION_LABEL,
            style = MaterialTheme.typography.labelMedium,
            color = SoftWhite,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        // Bounded (<=5), never a nested-LazyColumn concern the way a genuine
        // long list would be — mirrors EnrichmentEditionPicker's own
        // "not a scrolling strip, the set is small" posture (that
        // component's own KDoc), Column-of-rows here since text rows need
        // no chunked grid at all.
        Column(verticalArrangement = Arrangement.spacedBy(voxDims.spacerXxs)) {
            candidates.sortedBy { it.rank }.forEach { candidate ->
                EditionRow(
                    candidate = candidate,
                    selected = candidate.rank == selectedRank,
                    onSelect = { onSelect(candidate.rank) },
                    egressConsentEnabled = egressConsentEnabled,
                )
            }
        }
    }
}

@Composable
private fun EditionRow(
    candidate: DiscogsCandidateEntity,
    selected: Boolean,
    onSelect: () -> Unit,
    egressConsentEnabled: Boolean,
) {
    val voxDims = LocalVoxDimensions.current
    val title = candidate.title?.takeIf { it.isNotBlank() } ?: "Unknown release"
    val subCaption = listOfNotNull(
        candidate.year?.takeIf { it.isNotBlank() },
        candidate.labels.split(",").map(String::trim).firstOrNull { it.isNotBlank() },
        candidate.catalogNumber?.takeIf { it.isNotBlank() },
    ).joinToString(" · ").ifBlank { null }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(voxDims.spacerXs))
            .then(
                if (selected) {
                    Modifier.border(2.dp, WarmWhiteAccent, RoundedCornerShape(voxDims.spacerXs))
                } else {
                    Modifier
                },
            )
            .semantics {
                contentDescription = if (selected) "$title, $SELECTED_DESC" else title
            }
            .clickable(onClick = onSelect)
            // A candidate with no
            // year/label/catalog (subCaption null) would collapse this row to a
            // single text line's own height (~32-40dp), below the 48dp touch
            // floor. minimumInteractiveComponentSize() floors the CLICKABLE
            // row itself to 48dp regardless of content height, same idiom
            // EnrichmentEditionPicker's own tile touch targets rely on.
            .minimumInteractiveComponentSize()
            .padding(horizontal = voxDims.spacerSm, vertical = voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // R-ART-PREVIEW — a small, governed, NON-CACHED remote thumbnail
        // (DiscogsRemoteThumbnail's own class KDoc); a null imageUrl (an
        // honest Discogs absence) renders that composable's own placeholder,
        // never a blank gap.
        DiscogsRemoteThumbnail(
            imageUrl = candidate.imageUrl,
            egressConsentEnabled = egressConsentEnabled,
            modifier = Modifier.size(voxDims.queueThumbnailWidth),
            cornerRadiusDp = 4.dp,
        )
        Spacer(modifier = Modifier.width(voxDims.spacerSm))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) WarmWhiteAccent else SoftWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subCaption != null) {
                Text(
                    text = subCaption,
                    style = MaterialTheme.typography.labelSmall,
                    color = DimWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            MarkerPill(label = DiscogsReviewCopy.SELECTED_MARKER_LABEL, color = WarmWhiteAccent)
        }
    }
}

private const val SELECTED_DESC = "selected"
