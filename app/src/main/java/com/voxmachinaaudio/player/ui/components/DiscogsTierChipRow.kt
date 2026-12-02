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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier
import com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Discogs review-queue confidence-tier filter chip row.
 *
 * **Adapts [EnrichmentTierChipRow]'s own grammar VERBATIM**
 * (`registry.L2` filter-chip-row canon: `LazyRow`,
 * natural-width chips, horizontal scroll, count folded into the single-line
 * label, `null` selection = "All") — a PARALLEL file rather than generalizing
 * that component over a type param, same posture every other Discogs UI
 * component takes against its AcoustID sibling. Named
 * delta: [DiscogsConfidenceTier] (three bands: EXACT/POSSIBLE/WEAK) instead
 * of [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier]
 * (four: FILL/CONFLICT/CONTESTED/SILENT) — a continuous confidence
 * score bucketed into three bands, never AcoustID's own FILL/CONFLICT
 * verdict ladder (Discogs has none, class KDoc on
 * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate]).
 * Chip labels are the SAME
 * full "Exact match"/"Possible match"/"Weak match" forms
 * [DiscogsReviewCopy.confidenceLabel]'s own per-row pill speaks
 * ([DiscogsReviewCopy.confidenceTierChipLabel] reuses those constants
 * verbatim), restoring the "match" qualifier the AcoustID sibling's own
 * `"Strong match · N"` chips carry — the SHORT bare-noun form
 * ("Exact"/"Possible"/"Weak") read out of register against that sibling.
 */
@Composable
fun DiscogsTierChipRow(
    counts: Map<DiscogsConfidenceTier, Int>,
    totalCount: Int,
    selected: DiscogsConfidenceTier?,
    onSelect: (DiscogsConfidenceTier?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    LazyRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
    ) {
        item {
            TierChip(
                label = "${DiscogsReviewCopy.confidenceTierChipLabel(null)} · $totalCount",
                isSelected = selected == null,
                onClick = { onSelect(null) },
            )
        }
        // Only surface tiers that actually have members (plus the currently
        // selected one, so an active filter never vanishes as its count
        // drops to 0) — mirrors EnrichmentTierChipRow's own visibleTiers
        // filter exactly.
        val visibleTiers = DiscogsConfidenceTier.entries.filter { (counts[it] ?: 0) > 0 || selected == it }
        items(visibleTiers) { tier ->
            val count = counts[tier] ?: 0
            TierChip(
                label = "${DiscogsReviewCopy.confidenceTierChipLabel(tier)} · $count",
                isSelected = selected == tier,
                onClick = { onSelect(tier) },
            )
        }
    }
}

@Composable
private fun TierChip(label: String, isSelected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = isSelected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MatteBlack,
            labelColor = WarmWhiteAccent,
            selectedContainerColor = WarmWhiteAccent.copy(alpha = 0.18f),
            selectedLabelColor = WarmWhiteAccent,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = isSelected,
            borderColor = DimWhite.copy(alpha = 0.4f),
            selectedBorderColor = WarmWhiteAccent,
        ),
    )
}
