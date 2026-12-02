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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Evidentiary renders proving F2 (Rite of the Trued Nave, tablet-landscape
 * fix pass) — [FingerprintScopeScreen]'s folder `LazyColumn` is the sole
 * `weight(1f)` scroll region beneath a fixed header/disclosure/nav/
 * select-all stack, never an unbounded `Column`. An 18-folder top-level
 * [FolderNode] fixture is deep enough that the list MUST scroll past the
 * 800dp canvas — if the list were unbounded (rather than `weight(1f)`) the
 * fixed chrome above/below it would be pushed off-canvas; this fixture is
 * the proof that doesn't happen. Rendered at 1280×800 landscape (the many
 * rows + full fixed-chrome stack above them stay on-canvas and scrollable)
 * and 411×914 phone-portrait.
 *
 * Sibling to [MetadataArtworkTabletPreviews]'s own tablet/frame pattern —
 * hand-built fixtures, no ViewModel, `VoxDimensions.from(widthDp, heightDp)`
 * via [LocalVoxDimensions].
 *
 * `./gradlew :app:updateDebugScreenshotTest --tests "*FingerprintScopeTablet*"`
 */

@PreviewTest
@Preview(
    name = "FingerprintScope — Tablet Landscape 1280×800 (18 folders, mixed tri-state)",
    widthDp = 1280, heightDp = 800,
)
@Composable
private fun FingerprintScopeTabletLandscape() = FingerprintScopeFixture(1280, 800)

@PreviewTest
@Preview(
    name = "FingerprintScope — Phone Portrait 411×914 (18 folders, mixed tri-state)",
    widthDp = 411, heightDp = 914,
)
@Composable
private fun FingerprintScopePhonePortrait() = FingerprintScopeFixture(411, 914)

@Composable
private fun FingerprintScopeFixture(widthDp: Int, heightDp: Int) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                FingerprintScopeScreen(
                    tree = fingerprintScopeTreeFixture(),
                    exclusions = setOf(
                        "/storage/emulated/0/Music/Bootlegs & Radio Rips",
                        "/storage/emulated/0/Music/Podcasts (Wrongly Scanned)",
                    ),
                    onToggleFolder = { _, _ -> },
                    onSelectAllInFolder = {},
                    onSelectNoneInFolder = {},
                    onBack = {},
                )
            }
        }
    }
}

/** 18 top-level folders under a single library root — deep enough to force
 *  scroll on any canvas this screen renders at, proving the LazyColumn stays
 *  the sole `weight(1f)` scroll region beneath the fixed header/disclosure/
 *  nav/select-all chrome above it. */
private fun fingerprintScopeTreeFixture(): List<FolderNode> {
    val names = listOf(
        "Vox Ensemble — Complete Works",
        "Lantern & Coal",
        "The Halvorsen Consort",
        "Static Harbor",
        "Bootlegs & Radio Rips",
        "Podcasts (Wrongly Scanned)",
        "Classical — Chamber",
        "Classical — Orchestral",
        "Jazz Standards",
        "Field Recordings",
        "Hi-Res Purchases 2024",
        "Hi-Res Purchases 2025",
        "SACD Rips",
        "DSD Transfers",
        "Compilations",
        "Soundtracks",
        "Live Bootlegs (Unofficial)",
        "Miscellaneous / Unsorted",
    )
    return names.map { name ->
        FolderNode(
            path = "/storage/emulated/0/Music/$name",
            name = name,
            subfolders = emptyList(),
            tracks = emptyList(),
        )
    }
}
