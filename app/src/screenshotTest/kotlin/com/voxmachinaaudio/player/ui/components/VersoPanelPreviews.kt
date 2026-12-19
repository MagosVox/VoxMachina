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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.ARTWORK_CEILING
import com.voxmachinaaudio.player.ui.util.ARTWORK_FLOOR
import com.voxmachinaaudio.player.ui.util.LocalNowPlayingBudget
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.ResolvedBudget

/**
 * Rite of the Trued Obverse — Gate 2 display golden (RE-DERIVED, not cherry-picked — the
 * branch tip at `b9eb39977` was the pre-Charge-1, Errant-refuted state; campaign §6 Gate 2).
 * [VersoImage] (the display leaf inside [VersoPanel]) is not itself reachable from a
 * `produceState`/Coil-fed caller in a `@Preview`, so this fixture exercises the leaf with a
 * canvas-drawn bitmap standing in for a decoded back-cover file read.
 *
 * **Nesting mirrors TRUE production (blocking close criterion (b) — no phantom fraction
 * wrapper).** [VersoImage] applies a bare `.fillMaxWidth().aspectRatio(1f)` — it does NOT
 * re-apply `artworkFraction` (see [VersoPanel]'s own GV-9 KDoc: the CURRENT
 * `NowPlayingScreen.ChartaReveal` call site already wraps the ENTIRE reveal panel in
 * `.fillMaxWidth(resolved.artworkFraction).aspectRatio(1f)` — every row inside its
 * `verticalScroll` Column, including the back-cover tile, composes inside a parent already
 * sized to that square). [VersoImageFrame] below nests the SAME two containers production
 * does: an outer `.fillMaxWidth(artworkFraction).aspectRatio(1f)` box standing in for the
 * `ChartaReveal(...)` call site's own modifier, and a `.padding(spacerMd)` Column standing in
 * for `ChartaReveal`'s own `verticalScroll` reveal Column — the same margin every sibling tag
 * row already takes. `artworkFraction` is applied EXACTLY ONCE in this chain, matching the
 * real one.
 *
 * **Multi-fixture budgets (blocking close criterion (d)).** Two representative
 * [ResolvedBudget.artworkFraction] values, both portrait: [ARTWORK_FLOOR] (0.55 — the
 * Tier-3 deficit floor) and [ARTWORK_CEILING] (1.0, the full content width: the Tier-1 solved
 * ceiling), so the golden set is not scoped to the deficit case alone.
 *
 * **Landscape golden dropped (Geometricus P2, campaign §6 Gate 2 — "scope-or-drop the
 * ambiguous landscape golden").** The parked branch carried a single Tablet Landscape
 * fixture whose representativeness was never argued; this gate scopes to portrait, where
 * [ARTWORK_FLOOR]/[ARTWORK_CEILING] are doctrinal width fractions (NowPlayingBudget.kt:36).
 * Landscape/Compact-Short on-glass measurement is the Regent-reserved device-proof
 * (campaign §6 Gate 2 criterion (c)), not a golden-fixture concern.
 *
 * **What GV-9 requires, and what these goldens make visible:**
 * 1. The tile is square (`aspectRatio(1f)`), sized by its outer container to the fixture
 *    fraction minus the inner Column's `spacerMd` margin — the SAME framing the front
 *    album-art tile's sibling rows share, not a doubly-fractioned shrink.
 * 2. The back cover is shown WHOLE via `ContentScale.Fit`, never cropped — proven by a
 *    deliberately non-square (1200×980) fixture bitmap. A `Fit` render letterboxes this
 *    inside the square tile; a `Crop` render would slice off the mock title bar / barcode.
 * 3. NO added background/letterbox tint — [MatteBlack] here reproduces the reveal's own
 *    scrim field, not a tint painted ON the image.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest --tests "*VersoPanelPreviews*"
 */

// ── Fixture bitmap ──────────────────────────────────────────────────────

/**
 * Deliberately non-square (1200×980) so `ContentScale.Fit`'s letterbox is unmistakable in
 * the golden: dark charcoal field, a lighter title bar near the top, ~10 evenly-spaced
 * light "tracklist" rules down the left 60%, and an alternating-bar "barcode" block in the
 * bottom-right corner.
 */
private fun buildFixtureBackCoverBitmap(): Bitmap {
    val width = 1200
    val height = 980
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    paint.color = Color.rgb(0x22, 0x22, 0x24)
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)

    paint.color = Color.rgb(0x55, 0x55, 0x5a)
    canvas.drawRect(60f, 60f, width - 60f, 160f, paint)

    paint.color = Color.rgb(0xb8, 0xb8, 0xbe)
    val trackLeft = 60f
    val trackRight = width * 0.60f
    val trackTop = 220f
    val trackBottom = height - 140f
    val rowCount = 10
    val rowSpan = (trackBottom - trackTop) / rowCount
    for (row in 0 until rowCount) {
        val y = trackTop + row * rowSpan + rowSpan * 0.5f
        canvas.drawRect(trackLeft, y - 6f, trackRight, y + 6f, paint)
    }

    val barcodeWidth = 220f
    val barcodeHeight = 90f
    val barcodeLeft = width - 60f - barcodeWidth
    val barcodeTop = height - 60f - barcodeHeight
    paint.color = Color.rgb(0xea, 0xea, 0xea)
    canvas.drawRect(barcodeLeft, barcodeTop, barcodeLeft + barcodeWidth, barcodeTop + barcodeHeight, paint)
    paint.color = Color.rgb(0x18, 0x18, 0x1a)
    var barX = barcodeLeft + 8f
    var barIndex = 0
    while (barX < barcodeLeft + barcodeWidth - 8f) {
        val barW = if (barIndex % 3 == 0) 6f else 3f
        canvas.drawRect(barX, barcodeTop + 8f, barX + barW, barcodeTop + barcodeHeight - 8f, paint)
        barX += barW + 4f
        barIndex++
    }

    return bitmap
}

// ── Frame ────────────────────────────────────────────────────────────────

/**
 * Representative [ResolvedBudget] pinned to [artworkFraction] — only that field matters to
 * [VersoImage]'s sizing chain; the control-cluster fields are never consulted by it, so
 * they carry harmless placeholder zeros rather than a fabricated full solve.
 */
private fun representativeBudget(artworkFraction: Float): ResolvedBudget = ResolvedBudget(
    artworkFraction = artworkFraction,
    playButtonSize = 0.dp,
    innerRingSize = 0.dp,
    cogOrnamentSize = 0.dp,
    progressRingSize = 0.dp,
    playIconSize = 0.dp,
    scrubberHeight = 0.dp,
    skipButtonSize = 0.dp,
    skipIconSize = 0.dp,
    deficitWarning = false,
    artGap = 0.dp,
    spacerXs = 0.dp,
    tabletLandscape = false,
)

@Composable
private fun VersoImageFrame(artworkFraction: Float) {
    val fixtureBitmap = buildFixtureBackCoverBitmap()
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalNowPlayingBudget provides representativeBudget(artworkFraction)) {
            val voxDims = LocalVoxDimensions.current
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
                contentAlignment = Alignment.Center,
            ) {
                // Outer container — stands in for the ChartaReveal(...) call site's own
                // modifier (`.fillMaxWidth(resolved.artworkFraction).aspectRatio(1f)`), the
                // ONE place `artworkFraction` is applied in the real chain.
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth(LocalNowPlayingBudget.current.artworkFraction)
                        .aspectRatio(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    // Inner Column — stands in for ChartaReveal's own `verticalScroll` reveal
                    // Column, which is itself `.fillMaxSize()` before its
                    // `.padding(horizontal = voxDims.spacerMd, vertical = voxDims.spacerMd)` —
                    // the same margin every sibling tag row already takes.
                    Column(modifier = Modifier.fillMaxSize().padding(voxDims.spacerMd)) {
                        VersoImage(painter = BitmapPainter(fixtureBitmap.asImageBitmap()))
                    }
                }
            }
        }
    }
}

// ── Goldens ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "VersoImage — Phone Portrait, ARTWORK_FLOOR (0.55) deficit-tier, Fit-letterboxed (411×914)",
    widthDp = 411, heightDp = 914,
)
@Composable
private fun VersoImagePhonePortraitFloorPreview() = VersoImageFrame(artworkFraction = ARTWORK_FLOOR)

@PreviewTest
@Preview(
    name = "VersoImage — Phone Portrait, ARTWORK_CEILING (1.0) solved-tier, Fit-letterboxed (411×914)",
    widthDp = 411, heightDp = 914,
)
@Composable
private fun VersoImagePhonePortraitCeilingPreview() = VersoImageFrame(artworkFraction = ARTWORK_CEILING)

@PreviewTest
@Preview(
    name = "VersoImage — Tablet Portrait, ARTWORK_CEILING (1.0) solved-tier, Fit-letterboxed (800×1280)",
    widthDp = 800, heightDp = 1280,
)
@Composable
private fun VersoImageTabletPortraitCeilingPreview() = VersoImageFrame(artworkFraction = ARTWORK_CEILING)
