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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * "Metadata & Artwork" HUB: two source options + Recent
 * Updates, source-agnostic. The consent controls, folder scope, review queue
 * and contribution controls live one hop below, in [AcoustIdSettingsScreen].
 *
 * **Mirrors [com.voxmachinaaudio.player.ui.screens.LibraryManagementScreen]'s
 * own two-hop nav shape**: a dumb,
 * parameter-driven composable; all nav/SAF ceremony lives at the Route
 * layer in `MainActivity`. Reached via Settings → LIBRARY → "Metadata &
 * Artwork" ›.
 *
 * Hosts, in order:
 *  1. **"AcoustID" ›**: one-line description, routes to
 *     [AcoustIdSettingsScreen] (the consent controls, folder scope, the
 *     review-queue entry, and the contribution controls).
 *  2. **"Discogs" ›**: one-line description, routes to
 *     [DiscogsSettingsScreen] (the consent toggle + inline
 *     disclosure, and its own review-queue entry).
 *  3. **"Recent Updates" ›**: source-agnostic. Both
 *     sources' applied fields live on the SAME shared
 *     [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity] row,
 *     so ONE history/revert surface, reached from ONE place,
 *     is the correct shape; a per-source Recent Updates would either
 *     duplicate rows or arbitrarily split a single song's mixed-origin
 *     field set across two screens. **[EnrichmentRecentUpdatesScreen] does
 *     NOT origin-badge fields:**
 *     the pill stays the hardcoded "From the web," source-agnostic on
 *     purpose, unchanged by which source(s) touched the row. See that
 *     screen's own class KDoc for the full account.
 *
 * Neither source option is itself consent-gated for REACHABILITY (the
 * review queue is always reachable); each spoke's own
 * consent toggle gates its OWN network egress, not whether the listener can
 * see the settings screen that hosts it.
 *
 * **The hub does not render
 * [EnrichmentReviewCopy.FEATURE_SUMMARY_HEADER] at all** (the paragraph is
 * carried in full by [AcoustIdSettingsScreen] itself). The AcoustID row here shows ONLY its
 * one-line [EnrichmentReviewCopy.ACOUSTID_SOURCE_ENTRY_SUBTITLE], exactly
 * mirroring the Discogs row's own [EnrichmentReviewCopy.DISCOGS_SOURCE_ENTRY_SUBTITLE];
 * a listener who taps into either spoke reads the full feature paragraph
 * there, once, not twice.
 *
 * **Each source row shows its own live consent
 * state** ([acoustIdEgressConsentEnabled]/[discogsEgressConsentEnabled],
 * threaded from `EnrichmentPreferenceStore` at the Route layer), mirroring
 * the "N of M folders" live-value pattern the folder-scope/review-queue
 * rows one level deeper already use, so a listener can tell On from Off without navigating a hop
 * deeper.
 *
 * **The status is its OWN trailing
 * element on the title row, never glued onto the subtitle string.** Concatenating
 * `subtext = SUBTITLE + hubSourceStatusSuffix(enabled)` would render "...and cover art. — On", a
 * period immediately followed by an em-dash mid-sentence, a garbled
 * fragment. `HubSourceRow` takes a separate [HubSourceRow.statusLabel]
 * param, rendered as its own muted `Text` trailing the title (same row,
 * NOT the subtitle line), a visually distinct beat, never a continuation
 * of the subtitle sentence.
 */
@Composable
fun MetadataArtworkScreen(
    onAcoustIdTap: () -> Unit,
    onDiscogsTap: () -> Unit,
    onRecentUpdatesTap: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    acoustIdEgressConsentEnabled: Boolean = false,
    discogsEgressConsentEnabled: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    // Settings/nav-hub page (not a list/detail
    // workflow): takes the reading-column cap on wide/landscape canvases.
    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.spacerMd),
        ) {
            VoxScreenHeader(
                title = EnrichmentReviewCopy.METADATA_ARTWORK_PAGE_TITLE,
                onBack = onBack,
            )
            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            HubSourceRow(
                title = EnrichmentReviewCopy.ACOUSTID_SOURCE_ENTRY_TITLE,
                subtext = EnrichmentReviewCopy.ACOUSTID_SOURCE_ENTRY_SUBTITLE,
                statusLabel = EnrichmentReviewCopy.hubSourceStatusLabel(acoustIdEgressConsentEnabled),
                onClick = onAcoustIdTap,
            )
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            HubSourceRow(
                title = EnrichmentReviewCopy.DISCOGS_SOURCE_ENTRY_TITLE,
                subtext = EnrichmentReviewCopy.DISCOGS_SOURCE_ENTRY_SUBTITLE,
                statusLabel = EnrichmentReviewCopy.hubSourceStatusLabel(discogsEgressConsentEnabled),
                onClick = onDiscogsTap,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            HubSourceRow(
                title = EnrichmentReviewCopy.RECENT_UPDATES_ENTRY_ROW_TITLE,
                subtext = EnrichmentReviewCopy.RECENT_UPDATES_ENTRY_ROW_SUBTEXT,
                onClick = onRecentUpdatesTap,
            )
        }
    }
}

/** [statusLabel]: `null`
 *  (the Recent Updates row, which carries no consent state at all) renders
 *  the title alone. A non-null value
 *  (AcoustID/Discogs, each threading their own live On/Off) renders as its
 *  OWN muted `Text`, trailing the title on the SAME row, never appended to
 *  [subtext]. */
@Composable
private fun HubSourceRow(title: String, subtext: String, onClick: () -> Unit, statusLabel: String? = null) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .minimumInteractiveComponentSize(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = WarmWhiteAccent, modifier = Modifier.weight(1f))
            if (statusLabel != null) {
                Spacer(modifier = Modifier.width(voxDims.spacerXs))
                Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = DimWhite.copy(alpha = 0.7f))
            }
        }
        Text(subtext, style = MaterialTheme.typography.bodySmall, color = DimWhite)
    }
}
