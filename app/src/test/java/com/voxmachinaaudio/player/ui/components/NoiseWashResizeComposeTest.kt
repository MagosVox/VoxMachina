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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.onRoot
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Hosts the Noise Wash style in a box that starts portrait-shaped (1080 x 1920 px), draws a frame, then resizes the box
 * landscape-shaped (1920 x 1000 px) and draws again, and back. The column count follows the measured size, so the frame
 * drawn straight after a resize must use the buffers that match its own width; a draw reading a newer column count
 * against the older buffers fails with an index error here.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class NoiseWashResizeComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var widthPx by mutableStateOf(1080)
    private var heightPx by mutableStateOf(1920)
    private var hostDraws = 0

    private companion object {
        const val WASH_LIT_CHANNEL = 12
    }

    @Test
    fun `noise wash draws a frame straight after a portrait to landscape resize and back`() {
        rule.setContent {
            val density = LocalDensity.current
            Box(
                Modifier
                    .requiredSize(with(density) { widthPx.toDp() }, with(density) { heightPx.toDp() })
                    .drawBehind { hostDraws++ },
            ) {
                NoiseWashAmbient(AmbientPalette.fallback("test artist"))
            }
        }
        for ((w, h) in listOf(1080 to 1920, 1920 to 1000, 1080 to 1920, 1920 to 1200)) {
            widthPx = w
            heightPx = h
            rule.waitForIdle()
            val view = (rule.onRoot().fetchSemanticsNode().root as ViewRootForTest).view
            // A software draw of the host view runs the composable's draw lambda on this thread.
            val before = hostDraws
            val drawn = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(drawn))
            assertTrue("no frame was drawn at ${w}x$h", hostDraws > before)
            // The wash paints palette-coloured noise over black at alpha up to 0.42, so an opaque pixel with a channel of at
            // least WASH_LIT_CHANNEL (of 255) is neither transparent nor matte black: the wash lambda itself ran.
            var lit = 0
            val px = IntArray(drawn.width * drawn.height)
            drawn.getPixels(px, 0, drawn.width, 0, 0, drawn.width, drawn.height)
            for (p in px) {
                val a = (p ushr 24) and 0xFF
                val m = maxOf((p ushr 16) and 0xFF, (p ushr 8) and 0xFF, p and 0xFF)
                if (a == 0xFF && m >= WASH_LIT_CHANNEL) lit++
            }
            assertTrue("no wash-coloured pixel in the ${view.width}x${view.height} draw at ${w}x$h", lit > 0)
        }
    }
}
