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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * The library view selector shared by the local library and a server browse: four equal-weight
 * peer chips (Tracks / Artists / Albums / Folders), the Artists chip a dropdown over
 * {[LibraryViewMode.ARTISTS], [LibraryViewMode.ALBUM_ARTISTS]}.
 *
 * [gatedReasons] marks views that cannot be chosen; an absent key is live. A gated top-level chip
 * stays tappable but dim: a tap shows its reason in a small popup and never calls
 * [onViewModeChanged] (a disabled clickable would swallow the tap). The Artists chip stays live
 * while either of its two views is live; a gated view inside its dropdown is a [GatedMenuItem]
 * that states its reason in place. When both are gated the chip itself is gated.
 */
@Composable
fun ViewModeSelector(
    viewMode: LibraryViewMode,
    onViewModeChanged: (LibraryViewMode) -> Unit,
    gatedReasons: Map<LibraryViewMode, String> = emptyMap(),
) {
    val voxDims = LocalVoxDimensions.current
    // registry.L2 mode-selector tab strip zone: Row + weight(1f) per VoxChip so the
    // four peer options (Tracks / Artists / Albums / Folders) fill screen width at equal
    // 25% each. Label enforces maxLines=1 + Ellipsis as the canonical fallback for the
    // narrowest Compact bucket — equal-width coherence takes priority over natural-width
    // preservation. Compare filter-chip zone (LazyRow, natural widths, scrollable) which
    // governs unbounded dynamic chip sets.
    //
    // The strip does not iterate
    // LibraryViewMode.entries (that set also contains ALBUM_ARTISTS, which is
    // presented under the Artists chevron rather than as its own top-level chip).
    // A curated top-level list of four peer chips;
    // the Artists chip is a dropdown trigger over {ARTISTS, ALBUM_ARTISTS}, mirroring
    // the Tracks-sort dropdown-trigger idiom (the sort VoxChip + DropdownMenu
    // in LibraryScreen). Label stays the stable literal "Artists": a variable "Album Artists"
    // label cannot fit the equal-width chip at any bucket without marquee, which is a
    // registry.L2 canon violation. Active variant is denoted inside the dropdown by
    // WarmWhiteAccent + SemiBold (sort-menu precedent), not by mutating the chip label.
    val topLevelModes = remember { listOf(LibraryViewMode.TRACKS, LibraryViewMode.ARTISTS, LibraryViewMode.ALBUMS, LibraryViewMode.FOLDERS) }
    var showArtistsDropdown by remember { mutableStateOf(false) }
    // The top-level chip whose reason popup is open, if any.
    var reasonPopupFor by remember { mutableStateOf<LibraryViewMode?>(null) }
    val isArtistsFacetActive = viewMode == LibraryViewMode.ARTISTS || viewMode == LibraryViewMode.ALBUM_ARTISTS
    val artistsChipReason =
        if (LibraryViewMode.ALBUM_ARTISTS in gatedReasons) gatedReasons[LibraryViewMode.ARTISTS] else null
    // A popup is open only while its chip still has a reason; when the reason clears the popup
    // closes, so a later re-grey does not reopen it.
    reasonPopupFor?.let { open ->
        val openReason = if (open == LibraryViewMode.ARTISTS) artistsChipReason else gatedReasons[open]
        LaunchedEffect(open, openReason) { if (openReason == null) reasonPopupFor = null }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            // The sub-tab strip and this strip are both registry.L2 mode-strips stacked back to back, each
            // carrying a full spacerSm of vertical padding; a doubled gap reads as dead space between them.
            // This strip therefore carries NO top inset, so the inter-strip gap is a single spacerSm,
            // governed entirely by the sub-tab Row's own bottom padding (the header gap above the sub-tab strip
            // and the Streaming-path gap are both preserved).
            .padding(bottom = voxDims.spacerSm)
            .padding(horizontal = voxDims.horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        topLevelModes.forEach { mode ->
            val chipReason = if (mode == LibraryViewMode.ARTISTS) artistsChipReason else gatedReasons[mode]
            Box(modifier = Modifier.weight(1f)) {
                if (mode == LibraryViewMode.ARTISTS) {
                    VoxChip(
                        modifier = Modifier.fillMaxWidth(),
                        selected = chipReason == null && isArtistsFacetActive,
                        onClick = {
                            if (chipReason != null) reasonPopupFor = mode else showArtistsDropdown = true
                        },
                        // Chevron OVERLAID at the chip's right edge (Box + CenterEnd), NOT the M3
                        // trailingIcon slot — the slot's fixed ~26dp overhead was truncating "Artists".
                        // The label reserves only a slim 12dp on the right so the word fits, and the
                        // chevron is pinned to the edge and nudged outward to the chip's rim.
                        label = {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "Artists",
                                    color = if (chipReason != null) GatedLabelColor else Color.Unspecified,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 12.dp),
                                )
                                Icon(
                                    imageVector = Icons.Filled.ArrowDropDown,
                                    contentDescription = "Artist grouping options",
                                    tint = if (chipReason != null) GatedLabelColor else LocalContentColor.current,
                                    modifier = Modifier
                                        .align(Alignment.CenterEnd)
                                        .offset(x = 6.dp)
                                        .size(16.dp),
                                )
                            }
                        },
                    )
                    DropdownMenu(
                        expanded = showArtistsDropdown,
                        onDismissRequest = { showArtistsDropdown = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorderSmall(),
                    ) {
                        listOf(
                            LibraryViewMode.ARTISTS to "Artists",
                            LibraryViewMode.ALBUM_ARTISTS to "Album Artists",
                        ).forEach { (facet, facetLabel) ->
                            GatedMenuItem(
                                label = facetLabel,
                                gatedReason = gatedReasons[facet],
                                selected = viewMode == facet,
                                onSelect = {
                                    onViewModeChanged(facet)
                                    showArtistsDropdown = false
                                },
                                textStyle = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                } else {
                    VoxChip(
                        modifier = Modifier.fillMaxWidth(),
                        selected = chipReason == null && viewMode == mode,
                        onClick = {
                            if (chipReason != null) reasonPopupFor = mode else onViewModeChanged(mode)
                        },
                        label = {
                            Text(
                                text = mode.name.lowercase().replaceFirstChar { it.uppercase() },
                                color = if (chipReason != null) GatedLabelColor else Color.Unspecified,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                }
                if (chipReason != null) {
                    DropdownMenu(
                        expanded = reasonPopupFor == mode,
                        onDismissRequest = { reasonPopupFor = null },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorderSmall(),
                    ) {
                        Text(
                            text = chipReason,
                            color = DimWhite,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

/** The label colour of a gated chip: the disabled-content alpha over [DimWhite]. */
private val GatedLabelColor = DimWhite.copy(alpha = 0.38f)

/**
 * The search field placeholder for [mode]. Every [LibraryViewMode] is listed
 * explicitly so a new mode is a build error here, not a wrong placeholder.
 * Tracks and Folders read "Search", the placeholder of the local Tracks header
 * search; the local library shows this function only for Artists, Album Artists
 * and Albums.
 */
fun searchPlaceholderFor(mode: LibraryViewMode): String = when (mode) {
    LibraryViewMode.ARTISTS -> "Search for artist name"
    LibraryViewMode.ALBUM_ARTISTS -> "Search for album artist name"
    LibraryViewMode.ALBUMS -> "Search for album name"
    LibraryViewMode.TRACKS -> "Search"
    LibraryViewMode.FOLDERS -> "Search"
}
