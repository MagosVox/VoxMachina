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
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.screens.COVER_CARD_ALPHA
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme

/**
 * The cover card and the modern Cantor dissolution's layers are one stack whose alphas come from
 * [cantorModernLayerAlphas]; it must read as the card alone at rest closed and as the opaque stack
 * faded as one group while it opens. Four previews draw over the SAME light, textured backdrop:
 *  - A [StackedCardAlonePreview]: the card composite alone (black 0.8 plate and the cover in one layer at
 *    [COVER_CARD_ALPHA], then the vignette sibling at the same factor).
 *  - B [StackedAtProgressZeroPreview]: the card at `cantorModernLayerAlphas(0.9, 0).card` plus the dissolution's
 *    bottom art, tint and scrim at that function's values at progress 0 (the real formula functions). Must match A
 *    within anti-aliasing.
 *  - C [StackedFadedAtHalfPreview]: the same stack at progress 0.5.
 *  - D [StackedGroupFadedAtHalfPreview]: the pre-translucency stack (opaque card with its vignette hidden as the shipped stack hides it, bottom art, tint,
 *    scrim at the plain formula alphas) drawn inside one offscreen group layer faded to lerp(0.9, 1, 0.5) = 0.95
 *    (a test reference only; the shipped layers never sit in a group layer). C must match D.
 * These reproduce the drawing rules; they do not compose the private screen.
 *
 * **TA1:** the stack at progress 0 draws the same pixels as the card alone.
 * **TA2:** at the middle of the dissolve the per-layer stack equals the group fade it replaces.
 */
private const val STACK_DP = 220

@Composable
private fun stackedArt(): BitmapPainter = remember {
    val size = 256
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val paint = Paint().apply {
        shader = LinearGradient(
            0f, 0f, size.toFloat(), size.toFloat(),
            intArrayOf(0xFFF2E6C8.toInt(), 0xFFB04A3A.toInt(), 0xFF1E3F66.toInt()),
            null, Shader.TileMode.CLAMP,
        )
    }
    AndroidCanvas(bmp).drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
    BitmapPainter(bmp.asImageBitmap())
}

@Composable
private fun StackedBackdrop(content: @Composable () -> Unit) {
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier.fillMaxSize().background(
                Brush.linearGradient(listOf(Color(0xFFE9E2D0), Color(0xFFC9D6E0), Color(0xFFEFD9C8))),
            ),
            contentAlignment = Alignment.Center,
        ) { content() }
    }
}

/** The dissolution's bottom art, tint and scrim at the given alphas, blurred as the dissolution blurs them. */
@Composable
private fun DissolutionLayers(progress: Float, bottomAlpha: Float, tintAlpha: Float, scrimAlpha: Float) {
    val art = stackedArt()
    val density = LocalDensity.current
    val shape = RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp)
    val tintBrush = remember { albumArtVignetteBrush() }
    val maxBlurPx = with(density) { (STACK_DP * 0.065f).coerceIn(8f, 48f).dp.toPx() }
    Box(modifier = Modifier.fillMaxSize().clip(shape)) {
        Image(
            painter = art,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .blurredAlphaLayer(blurRadiusPx = lerp(0f, maxBlurPx, progress), alpha = bottomAlpha),
        )
        Box(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = tintAlpha }.background(tintBrush))
        Box(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = scrimAlpha }.background(MatteBlack))
    }
}

@Composable
private fun CardLayer(alpha: Float, vignetteAlpha: Float) {
    val art = stackedArt()
    val shape = RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha }
            .clip(shape)
            .background(MatteBlack.copy(alpha = 0.8f)),
    ) {
        Image(painter = art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
    AlbumArtVignette(modifier = Modifier.fillMaxSize().clip(shape), targetAlpha = vignetteAlpha)
}

/** The card alone: the card composite and its vignette at the card alpha. */
@Composable
private fun CardAloneStack() = Box(Modifier.size(STACK_DP.dp)) { CardLayer(COVER_CARD_ALPHA, COVER_CARD_ALPHA) }

/** The shipped shape: the card at its share, its vignette hidden, the dissolution layers at the same function's values. */
@Composable
private fun FadedStack(progress: Float) {
    val m = cantorModernLayerAlphas(COVER_CARD_ALPHA, progress)
    Box(Modifier.size(STACK_DP.dp)) {
        CardLayer(m.card, 0f)
        DissolutionLayers(progress, m.bottomArt, m.tint, m.scrim)
    }
}

/** The pre-translucency stack at the plain formula alphas, in one offscreen group layer faded to g(p). */
@Composable
private fun GroupFadedStack(progress: Float) {
    val g = lerp(COVER_CARD_ALPHA, 1f, progress)
    val middle = rackFocusMiddleAlpha(progress)
    val tint = resolveVignetteAlphaFromScrim(middle)
    Box(
        Modifier
            .size(STACK_DP.dp)
            .graphicsLayer { alpha = g; compositingStrategy = CompositingStrategy.Offscreen },
    ) {
        CardLayer(1f, 0f)
        DissolutionLayers(progress, rackFocusBottomAlpha(progress), tint, middle)
    }
}

@PreviewTest
@Preview(name = "Stacked Card - A card alone", widthDp = 300, heightDp = 300)
@Composable
private fun StackedCardAlonePreview() = StackedBackdrop { CardAloneStack() }

@PreviewTest
@Preview(name = "Stacked Card - B card share plus dissolution at progress 0", widthDp = 300, heightDp = 300)
@Composable
private fun StackedAtProgressZeroPreview() = StackedBackdrop { FadedStack(0f) }

@PreviewTest
@Preview(name = "Stacked Card - C faded stack at progress 0.5", widthDp = 300, heightDp = 300)
@Composable
private fun StackedFadedAtHalfPreview() = StackedBackdrop { FadedStack(0.5f) }

@PreviewTest
@Preview(name = "Stacked Card - D group faded stack at progress 0.5", widthDp = 300, heightDp = 300)
@Composable
private fun StackedGroupFadedAtHalfPreview() = StackedBackdrop { GroupFadedStack(0.5f) }
