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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack

/**
 * Screenshot-test previews for [VinylGroovePlaceholder].
 *
 * These previews render through Google's Compose Preview Screenshot Testing
 * (`com.android.compose.screenshot`) via layoutlib on the JVM — no emulator or
 * hardware required. Used to iterate on the placeholder's visual composition
 * against the charter and reference image without the build/install/screenshot
 * round-trip to TC44Grip.
 *
 * Run:
 *   ./gradlew updateDebugScreenshotTest
 *
 * Output:
 *   app/build/outputs/screenshotTest-results/preview/debug/rendered/ (PNG files)
 */

@PreviewTest
@Preview(name = "Hero — 280dp static", widthDp = 280, heightDp = 280)
@Composable
private fun HeroStaticPreview() {
    Box(modifier = Modifier.fillMaxSize().background(MatteBlack).padding(8.dp)) {
        VinylGroovePlaceholder(
            modifier = Modifier.fillMaxSize(),
            spinning = false,
            cornerRadius = 12f,
        )
    }
}

@PreviewTest
@Preview(name = "Hero — 280dp spinning (initial frame)", widthDp = 280, heightDp = 280)
@Composable
private fun HeroSpinningPreview() {
    Box(modifier = Modifier.fillMaxSize().background(MatteBlack).padding(8.dp)) {
        VinylGroovePlaceholder(
            modifier = Modifier.fillMaxSize(),
            spinning = true,
            cornerRadius = 12f,
        )
    }
}

@PreviewTest
@Preview(name = "Hero — 360dp static (closer to phone hero art)", widthDp = 360, heightDp = 360)
@Composable
private fun HeroLargePreview() {
    Box(modifier = Modifier.fillMaxSize().background(MatteBlack).padding(16.dp)) {
        VinylGroovePlaceholder(
            modifier = Modifier.fillMaxSize(),
            spinning = false,
            cornerRadius = 12f,
        )
    }
}

@PreviewTest
@Preview(name = "Thumbnail — 56dp (library row)", widthDp = 80, heightDp = 80)
@Composable
private fun ThumbnailLibraryPreview() {
    Box(modifier = Modifier.fillMaxSize().background(MatteBlack).padding(4.dp)) {
        Box(modifier = Modifier.size(56.dp)) {
            VinylGroovePlaceholder(
                modifier = Modifier.fillMaxSize(),
                spinning = false,
                cornerRadius = 6f,
            )
        }
    }
}

@PreviewTest
@Preview(name = "Thumbnail — 48dp (artist row)", widthDp = 72, heightDp = 72)
@Composable
private fun ThumbnailArtistPreview() {
    Box(modifier = Modifier.fillMaxSize().background(MatteBlack).padding(4.dp)) {
        Box(modifier = Modifier.size(48.dp)) {
            VinylGroovePlaceholder(
                modifier = Modifier.fillMaxSize(),
                spinning = false,
                cornerRadius = 6f,
            )
        }
    }
}
