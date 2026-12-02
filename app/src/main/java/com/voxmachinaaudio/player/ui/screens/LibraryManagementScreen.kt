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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Library Management subpage. One interposed page reached via Settings → LIBRARY → Library
 * Management ›, holding Library Roots, the Ignore Prefix toggle and Manage Duplicates.
 *
 * Row order: Library Roots › → XS spacer → Ignore Prefix
 * toggle → XS spacer → Manage Duplicates › (terminal), followed by the two dedicated
 * subpage tap-outs: Metadata & Artwork › then Loudness Measurement ›.
 *
 * The Ignore Prefix toggle's wired state (`stripArticleOnArtistSort` +
 * `onStripArticleOnArtistSortChanged`) is plumbed through here unchanged. The DataStore
 * key is unchanged.
 *
 * The loudness cluster (acquisition/coverage/full-speed and backup/restore/export) lives on
 * its own dedicated [LoudnessManagementScreen], reached via the "Loudness Measurement" ›
 * tap-out, mirroring how [com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen]
 * is its own subpage. Library Management stays a lean nav page.
 */
@Composable
fun LibraryManagementScreen(
    stripArticleOnArtistSort: Boolean,
    onStripArticleOnArtistSortChanged: (Boolean) -> Unit,
    onLibraryRootsTap: () -> Unit,
    onManageDuplicatesTap: () -> Unit,
    /**
     * Null hides the row entirely (same "null hides" convention this screen already
     * uses for every other optional cluster) — a caller with no enrichment
     * wiring (e.g. a stale preview) simply omits it.
     */
    onMetadataArtworkTap: (() -> Unit)? = null,
    /**
     * Tap-out to the dedicated [LoudnessManagementScreen]. Null hides the row (same "null
     * hides" convention as [onMetadataArtworkTap]).
     */
    onLoudnessManagementTap: (() -> Unit)? = null,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = voxDims.spacerMd),
    ) {
        VoxScreenHeader(
            title = "LIBRARY MANAGEMENT",
            onBack = onBack,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // (1) Library Roots › — leaf tap-out (Column-wraps-MICS).
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onLibraryRootsTap)
                .minimumInteractiveComponentSize(),
        ) {
            Text(
                GrantedTreeStrings.SETTINGS_ENTRY_TITLE,
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            Text(
                GrantedTreeStrings.SETTINGS_ENTRY_SUBTEXT,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        // (2) Ignore Prefix — toggle (inter-row middle position, leading + trailing XS spacers).
        IgnorePrefixToggle(
            checked = stripArticleOnArtistSort,
            onCheckedChange = onStripArticleOnArtistSortChanged,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        // (3) Manage Duplicates › — leaf tap-out.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onManageDuplicatesTap)
                .minimumInteractiveComponentSize(),
        ) {
            Text(
                "Manage Duplicates",
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            Text(
                "Group identical songs across copies; rule the canonical.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }

        // (4) Metadata & Artwork › — leaf tap-out. Null hides the row (class KDoc).
        if (onMetadataArtworkTap != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onMetadataArtworkTap)
                    .minimumInteractiveComponentSize(),
            ) {
                Text(
                    "Metadata & Artwork",
                    style = MaterialTheme.typography.bodyLarge,
                    color = WarmWhiteAccent,
                )
                Text(
                    "Identify each song by its sound; keep only what you accept.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
        }

        // (5) Loudness Measurement › — leaf tap-out to the dedicated
        // LoudnessManagementScreen (UI/UX reorganization, class KDoc). Null
        // hides the row.
        if (onLoudnessManagementTap != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onLoudnessManagementTap)
                    .minimumInteractiveComponentSize(),
            ) {
                Text(
                    "Loudness Measurement",
                    style = MaterialTheme.typography.bodyLarge,
                    color = WarmWhiteAccent,
                )
                Text(
                    "Weigh each track's loudness across the library; hold the measured ledger.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
        }
    }
}

/**
 * Ignore Prefix toggle — lifted in SHAPE from the former [SettingsScreen] LIBRARY-section
 * site. Title color is [WarmWhiteAccent] to match the LIBRARY register (Refresh / Rescan /
 * Library Roots / Manage Duplicates all use WarmWhiteAccent).
 */
@Composable
private fun IgnorePrefixToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    androidx.compose.foundation.layout.Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Ignore Prefix",
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            Text(
                "Ignores ‘The’ when sorting by artists; display name remains unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(top = 2.dp, end = 8.dp),
            )
        }
        androidx.compose.material3.Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = androidx.compose.material3.SwitchDefaults.colors(
                checkedThumbColor = WarmWhiteAccent,
                checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                uncheckedThumbColor = DimWhite,
                uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
            ),
        )
    }
}
