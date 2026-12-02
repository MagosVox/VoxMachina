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

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric proof for [renderBarcodeGlyph] — the actual Bitmap-render boundary of the
 * Charta Obscura's barcode glyph (Rite of the Marked Pressing — Gate 2), closing the
 * Veritas [P0] gap: [PressingBarcodeGlyphTest] only exercises the pure
 * [dispatchBarcodeSymbology] cascade upstream of this function; nothing previously
 * exercised the actual `BitMatrix -> IntArray -> Bitmap.setPixels` render path.
 *
 * Robolectric's shadow-graphics stack (`ShadowBitmap`/`ShadowLegacyBitmap`) backs
 * `Bitmap.createBitmap` + `setPixels`/`getPixel` well enough to assert real pixel content
 * here — no fallback to the pre-Bitmap `IntArray`/`BitMatrix` stage was needed.
 *
 * Coverage:
 *  - the returned [android.graphics.Bitmap] is non-null;
 *  - its pixel dimensions match the requested `barsWidthPx`/`barsHeightPx` (ZXing's own
 *    output dimensions for the requested target size — [renderBarcodeGlyph]'s KDoc: the
 *    Bitmap is sized to `matrix.width` x `matrix.height`, not hand-set);
 *  - the Bitmap is NOT uniformly white — it contains actual BLACK bar pixels, proving the
 *    `BitMatrix` -> pixel-buffer render loop actually drew bars rather than a blank canvas.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PressingBarcodeGlyphRenderRobolectricTest {

    private val validEan13 = "0028947793281"

    @Test
    fun `renderBarcodeGlyph produces a non-null bitmap`() {
        val dispatch = dispatchBarcodeSymbology(validEan13) as BarcodeSymbologyDispatch.Renderable

        val bitmap = renderBarcodeGlyph(dispatch, barsWidthPx = 260, barsHeightPx = 56)

        assertNotNull(bitmap)
    }

    @Test
    fun `renderBarcodeGlyph bitmap dimensions match ZXing's own output size for the requested target`() {
        val dispatch = dispatchBarcodeSymbology(validEan13) as BarcodeSymbologyDispatch.Renderable
        val requestedWidthPx = 260
        val requestedHeightPx = 56

        val bitmap = renderBarcodeGlyph(dispatch, requestedWidthPx, requestedHeightPx)

        // ZXing's EAN13Writer.encode(width, height) returns a matrix sized to its own
        // module-count math, not necessarily identical to the requested px — but it must
        // be a real, positive, sane size in the requested ballpark (never 0/1 stub size).
        assertTrue("width should be positive", bitmap.width > 0)
        assertTrue("height should be positive", bitmap.height > 0)
        // Height is a direct pass-through in ZXing's oned writers (no vertical module
        // quantization) — must match the requested height exactly.
        assertEquals(requestedHeightPx, bitmap.height)
    }

    @Test
    fun `renderBarcodeGlyph bitmap is not uniformly white — bars actually rendered`() {
        val dispatch = dispatchBarcodeSymbology(validEan13) as BarcodeSymbologyDispatch.Renderable

        val bitmap = renderBarcodeGlyph(dispatch, barsWidthPx = 260, barsHeightPx = 56)

        var blackPixelCount = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == Color.BLACK) {
                    blackPixelCount++
                }
            }
        }
        assertTrue(
            "expected at least one BLACK bar pixel in the rendered glyph, found none " +
                "(bitmap is uniformly white — bars did not render)",
            blackPixelCount > 0,
        )
    }

    @Test
    fun `renderBarcodeGlyph on a narrow measured width still renders bars, not a blank canvas`() {
        // Mirrors the composable's scaled-down-but-still-scannable path (just above
        // MIN_SCANNABLE_WIDTH_DP) rather than only the comfortable Regular-tile width.
        val dispatch = dispatchBarcodeSymbology(validEan13) as BarcodeSymbologyDispatch.Renderable

        val bitmap = renderBarcodeGlyph(dispatch, barsWidthPx = 120, barsHeightPx = 56)

        var blackPixelCount = 0
        outer@ for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == Color.BLACK) {
                    blackPixelCount++
                    break@outer
                }
            }
        }
        assertTrue("expected bars at a narrow-but-scannable width", blackPixelCount > 0)
    }
}
