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
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Review-queue tier filter chip row.
 *
 * **`registry.L2` Filter chip row canon** (`LazyRow`, natural-width chips,
 * horizontal scroll) — explicitly NOT `DspScreen`'s equal-width single-line
 * strip (that zone is `registry.L2`'s Mode-selector tab strip, a different
 * canonical row for a different semantic: fixed peer options vs. a dynamic
 * filter set). Count folds INTO the single-line label — `"Strong match · 12"`
 * — no two-line chip variant, preserving the 32dp pill-height floor.
 *
 * `null` selection = "All".
 */
@Composable
fun EnrichmentTierChipRow(
    counts: Map<EnrichmentVerdictTier, Int>,
    totalCount: Int,
    selected: EnrichmentVerdictTier?,
    onSelect: (EnrichmentVerdictTier?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    LazyRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
    ) {
        item {
            TierChip(
                label = "All · $totalCount",
                isSelected = selected == null,
                onClick = { onSelect(null) },
            )
        }
        // Only surface tiers that actually have members (plus the currently
        // selected one, so an active filter never vanishes as its count drops to
        // 0) — a "No match · 0" chip is noise and it crowds the row off-screen.
        val visibleTiers = EnrichmentVerdictTier.entries.filter { (counts[it] ?: 0) > 0 || selected == it }
        items(visibleTiers) { tier ->
            val count = counts[tier] ?: 0
            TierChip(
                label = "${EnrichmentReviewCopy.tierCopy(tier).label} · $count",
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
