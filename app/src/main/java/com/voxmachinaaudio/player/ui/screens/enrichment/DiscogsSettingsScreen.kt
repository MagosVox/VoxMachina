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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.voxSwitchColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * "Discogs" spoke. Reached via [MetadataArtworkScreen] (the hub)'s own
 * "Discogs" entry row. Mirrors [AcoustIdSettingsScreen]'s own shape
 * (Column-wraps-MICS leaf rows, dumb parameter-driven composable, nav
 * ceremony at the Route layer), trimmed to what Discogs actually needs:
 *
 *  1. **The consent toggle + its INLINE disclosure**, the SAME
 *     structural requirement [AcoustIdSettingsScreen]'s own
 *     `EGRESS_CONSENT_DISCLOSURE` placement discipline documents: reachable
 *     directly beside the toggle it describes, never solely behind a
 *     Privacy Policy link. Default OFF (default-DENY).
 *  2. **The folder-scope entry ›.** Mirrors [AcoustIdSettingsScreen]'s own fingerprint
 *     folder-scope row exactly, backed by an INDEPENDENT exclusion table
 *     ([com.voxmachinaaudio.player.data.db.ExcludedDiscogsFolderEntity];
 *     see that class's own KDoc for why this is NOT a reuse of
 *     `excluded_fingerprint_folders`). Live "N of M folders" subtext, same
 *     shape as the fingerprint sibling's own entry row.
 *  3. **The review-queue entry ›** is always reachable, mirrors
 *     [AcoustIdSettingsScreen]'s own "review queue always reachable"
 *     posture (the queue's own empty state carries the "why nothing is
 *     here" story when consent is off).
 *
 * **NO fingerprint toggle, NO contribute entry**: Discogs is text-keyed,
 * read-only (no audio/fingerprint egress ever) and has no
 * AcoustID-Contribution-shaped public-write concept at all; neither control
 * has a Discogs analogue.
 */
@Composable
fun DiscogsSettingsScreen(
    discogsEgressConsentEnabled: Boolean,
    onDiscogsEgressConsentChanged: (Boolean) -> Unit,
    folderScopeInFolders: Int,
    folderScopeTotalFolders: Int,
    onFolderScopeTap: () -> Unit,
    onReviewQueueTap: () -> Unit,
    // Mirrors
    // [AcoustIdSettingsScreen]'s own `onRestartIdentification` param exactly;
    // see that param's own KDoc.
    onRestartIdentification: () -> Unit,
    // Mirrors
    // [AcoustIdSettingsScreen]'s own `onRequestRestartScopeCount` param.
    onRequestRestartScopeCount: suspend () -> Int,
    // Mirrors
    // [AcoustIdSettingsScreen]'s own `progressStatus` param exactly; see
    // that param's own KDoc.
    progressStatus: com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.spacerMd),
        ) {
            VoxScreenHeader(
                title = DiscogsReviewCopy.SETTINGS_PAGE_TITLE,
                onBack = onBack,
            )
            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            // Feature summary — mirrors AcoustIdSettingsScreen's own
            // FEATURE_SUMMARY_HEADER placement, with one deliberate
            // difference: header -> full feature description -> fenced-format
            // disclosure -> AcoustID-first advice line (Discogs only; the
            // AcoustID spoke has no counterpart) -> toggle(s) -> trimmed
            // inline consent line.
            Text(
                DiscogsReviewCopy.FEATURE_SUMMARY_HEADER,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.8f),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // Fenced-format disclosure: mirrors
            // AcoustIdSettingsScreen's own placement directly beneath its
            // feature-summary header.
            Text(
                EnrichmentReviewCopy.FENCED_FORMAT_DISCLOSURE,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            // AcoustID-first advice: always shown, whether or not consent is
            // on; bold (the Outfit family's heaviest declared face) and
            // opaque SoftWhite so it stands apart from the dimmed summary
            // paragraphs. Wraps in full, never truncated.
            Text(
                DiscogsReviewCopy.ACOUSTID_FIRST_ADVICE,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.ExtraBold),
                color = SoftWhite,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Row(
                modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    DiscogsReviewCopy.EGRESS_CONSENT_TOGGLE_TITLE,
                    style = MaterialTheme.typography.bodyLarge,
                    color = WarmWhiteAccent,
                    modifier = Modifier.weight(1f).padding(end = voxDims.spacerSm),
                )
                Switch(
                    checked = discogsEgressConsentEnabled,
                    onCheckedChange = onDiscogsEgressConsentChanged,
                    colors = voxSwitchColors(),
                )
            }
            // Inline disclosure — LOAD-BEARING structural requirement (class
            // KDoc): reachable directly beside the toggle it describes.
            Text(
                DiscogsReviewCopy.EGRESS_CONSENT_DISCLOSURE,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // Folder-scope entry. Sits WITH the consent toggle it refines,
            // same "no divider between the consent cluster and its own
            // scope entry" posture AcoustIdSettingsScreen's own layout
            // documents for its fingerprint-scope row.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onFolderScopeTap)
                    .minimumInteractiveComponentSize(),
            ) {
                Text(
                    DiscogsReviewCopy.FOLDER_SCOPE_ENTRY_ROW_TITLE,
                    style = MaterialTheme.typography.bodyLarge,
                    color = WarmWhiteAccent,
                )
                Text(
                    DiscogsReviewCopy.folderScopeEntrySubtext(folderScopeInFolders, folderScopeTotalFolders),
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }

            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            // Mirrors
            // AcoustIdSettingsScreen's own placement exactly: above the
            // review-queue entry, bounded by its OWN dividers on both sides
            // (must not read as prompt-and-remedy with the Restart
            // footer further down).
            EnrichmentSourceProgressSection(status = progressStatus)

            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onReviewQueueTap)
                    .minimumInteractiveComponentSize(),
            ) {
                Text(
                    DiscogsReviewCopy.REVIEW_QUEUE_ENTRY_TITLE,
                    style = MaterialTheme.typography.bodyLarge,
                    color = WarmWhiteAccent,
                )
                Text(
                    DiscogsReviewCopy.REVIEW_QUEUE_ENTRY_SUBTITLE,
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }

            // Restart Identification: mirrors AcoustIdSettingsScreen's own footer placement exactly,
            // sharing the SAME RestartIdentificationFooter composable (same
            // package, `internal` visibility).
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            RestartIdentificationFooter(
                explanation = DiscogsReviewCopy.RESTART_IDENTIFICATION_EXPLANATION,
                // The Discogs leg's
                // sole consent gate: the pill is dead while egress consent
                // is off, since nothing is ever admitted
                // to `pending_discogs_enrichment` without it.
                enabled = discogsEgressConsentEnabled,
                disabledCaption = DiscogsReviewCopy.RESTART_IDENTIFICATION_DISABLED_CAPTION,
                onRequestScopeCount = onRequestRestartScopeCount,
                onRestartIdentification = onRestartIdentification,
            )
        }
    }
}
